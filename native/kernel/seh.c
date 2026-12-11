/*
 * hakuX native core — structured exception handling: RtlRaiseException and
 * RtlUnwind, as the Xbox kernel runs x86 SEH.
 *
 * Handlers are title code, so the kernel's loops over the registration
 * chain (fs:[0]) run one handler at a time: each is called on the guest
 * stack with its return address at the SEH-return stub, and the loop goes on
 * when it returns there. A thread keeps a level per dispatch or unwind in
 * progress, since handlers raise and unwind in turn (a C++ handler unwinds
 * from inside the dispatch that found its catch). Around each call the
 * kernel links a registration of its own, as NT's RtlpExecuteHandler2 does:
 * an exception raised inside a handler reports the frame being handled
 * (nested), and an unwind that runs into one in progress takes over where
 * it was (collided).
 *
 * A C++ catch leaves by jumping to its continuation and never returns to
 * the dispatch: a level whose frame lies below the stack pointer is gone.
 */
#include "native/kernel/kernel.h"

#include <stdio.h>

/* EXCEPTION_RECORD */
#define ER_CODE    0x00
#define ER_FLAGS   0x04
#define ER_ADDRESS 0x0C
#define ER_NPARAMS 0x10
#define ER_INFO    0x14
#define ER_SIZE    0x50

#define EXCEPTION_NONCONTINUABLE 0x01u
#define EXCEPTION_UNWINDING      0x02u
#define EXCEPTION_EXIT_UNWIND    0x04u
#define EXCEPTION_STACK_INVALID  0x08u
#define EXCEPTION_NESTED_CALL    0x10u

enum { CONTINUE_EXECUTION, CONTINUE_SEARCH, NESTED_EXCEPTION, COLLIDED_UNWIND };

/* CONTEXT, the Xbox's: FloatSave is the FXSAVE image plus Cr0NpxState; no
 * debug registers and no data segment registers. */
#define CX_FLAGS  0x000
#define CX_FCW    0x004
#define CX_MXCSR  0x01C
#define CX_EDI    0x208
#define CX_ESI    0x20C
#define CX_EBX    0x210
#define CX_EDX    0x214
#define CX_ECX    0x218
#define CX_EAX    0x21C
#define CX_EBP    0x220
#define CX_EIP    0x224
#define CX_CS     0x228
#define CX_EFLAGS 0x22C
#define CX_ESP    0x230
#define CX_SS     0x234
#define CX_SIZE   0x238
#define CONTEXT_FULL 0x10007u /* control, integer, segments */

#define CHAIN_END     0xFFFFFFFFu
#define STATUS_UNWIND 0xC0000027u
#define CXX_EXCEPTION 0xE06D7363u /* MSVC's throw */

/* A level's guest frame, from its base up:
 *   +0   return address, the SEH-return stub (ESP as the handler starts)
 *   +4   ExceptionRecord, EstablisherFrame, ContextRecord, DispatcherContext
 *   +20  DISPATCHER_CONTEXT (ControlPc, ImageBase, FunctionEntry,
 *        EstablisherFrame, ContextRecord, LanguageHandler, HandlerData,
 *        HistoryTable, ScopeIndex, Fill0), as RtlpExecuteHandler2 builds it
 *   +60  the frame a nested raise or collided unwind reports
 *   +64  the kernel's registration around the call: Next, Handler, the frame
 *        being handled
 *   +76  CONTEXT; then the EXCEPTION_RECORD of an unwind given none, then
 *        the EXCEPTION_RECORD of a page fault raised here */
#define LV_DISP 20
#define DC_SIZE 40
#define DC_CONTROLPC 0
#define DC_IMAGEBASE 4
#define DC_FUNCENTRY 8
#define DC_ESTABLISHER 12
#define DC_CONTEXT 16
#define DC_LANGUAGEHANDLER 20
#define DC_HANDLERDATA 24
#define DC_HISTORYTABLE 28
#define DC_SCOPEINDEX 32
#define DC_FILL0 36
#define LV_NEST (LV_DISP + DC_SIZE)
#define LV_REG  (LV_NEST + 4)
#define LV_CTX  (LV_REG + 12)
#define LV_REC  (LV_CTX + CX_SIZE)
#define LV_FREC (LV_REC + ER_SIZE)
#define LV_SIZE (LV_FREC + ER_SIZE)

static uint32_t rd(NcKernel *k, uint32_t va)
{
    return nc_vm_rd32(k->vm, va);
}

static void wr(NcKernel *k, uint32_t va, uint32_t v)
{
    nc_vm_wr32(k->vm, va, v);
}

static uint32_t chain_head(NcKernel *k)
{
    return rd(k, k->kpcr_va); /* NT_TIB.ExceptionList */
}

static void set_chain_head(NcKernel *k, uint32_t reg)
{
    wr(k, k->kpcr_va, reg);
}

/* A guarded guest dword read: rd() reads the host reservation straight, so
 * an unmapped VA would return whatever the reservation holds there. */
static bool grd(NcKernel *k, uint32_t va, uint32_t *out)
{
    if (nc_vm_phys(k->vm, va) == UINT32_MAX || nc_vm_phys(k->vm, va + 3) == UINT32_MAX) {
        return false;
    }
    *out = rd(k, va);
    return true;
}

/* A RUNTIME_FUNCTION, 20 bytes: BeginAddress, EndAddress, ExceptionHandler,
 * HandlerData, PrologEndAddress — RVAs, as the PE .pdata section holds
 * them. */
#define RF_BEGIN 0
#define RF_END 4
#define RF_HANDLERDATA 12
#define RF_SIZE 20

/* The title image's exception directory (.pdata), as RtlLookupFunctionEntry
 * reads it: the PE header the XBE carries at its PE base address (XBE
 * header +0x13C) names the exception directory (data directory 3), whose
 * RUNTIME_FUNCTION entries hold the scope table the C++ handler reads as
 * DispatcherContext->HandlerData. (__try/__except handlers read their scope
 * table from the registration record instead — see step().) Parsed once per
 * title; no table when the image carries no directory or its table is not
 * mapped, in which case the dispatch falls back to the old stub
 * (HandlerData 0) — a C++ handler then declines exactly as it did before
 * this change.
 *
 * Retail XBEs do not carry the PE header in the loaded image: the PE base
 * points into zeroed header/BSS space (Rainbow Six: pe 00011880 reads
 * MZ=00000000, mapped), so this lookup finds nothing there — and on x86
 * that is harmless. __except_handler3 reads its scope table from the
 * registration record, and a C++ frame handler gets its FuncInfo from the
 * thunk the registration points at, not from HandlerData; the
 * DispatcherContext is reserved for both. The lookup stays for images
 * that do carry a PE header (homebrew/debug), but a missing directory
 * does not explain a handler declining. */
static uint32_t s_exc_for_base, s_exc_pe, s_exc_dir_va, s_exc_dir_size;
static uint32_t s_exc_table, s_exc_count, s_exc_image;
static bool s_exc_tried;
static unsigned s_exc_why; /* last logged failure step, for the per-step log */
static uint32_t s_exc_why_v;

/* Why exc_table() found no directory: the single generic line hid whether
 * the PE header was unmapped, the signature was wrong, or the directory
 * was genuinely empty. */
enum {
    EXC_FAIL_NONE = 0,
    EXC_FAIL_NO_PE_BASE,
    EXC_FAIL_PE_UNMAPPED,
    EXC_FAIL_BAD_MZ,
    EXC_FAIL_LFANEW_UNMAPPED,
    EXC_FAIL_LFANEW_RANGE,
    EXC_FAIL_PE_SIG_UNMAPPED,
    EXC_FAIL_BAD_PE_SIG,
    EXC_FAIL_OPT_UNMAPPED,
    EXC_FAIL_NOT_PE32,
    EXC_FAIL_DIR_UNMAPPED,
    EXC_FAIL_DIR_EMPTY,
};

static const char *exc_fail_text(unsigned why)
{
    switch (why) {
    case EXC_FAIL_NO_PE_BASE: return "no PE base in XBE header";
    case EXC_FAIL_PE_UNMAPPED: return "PE header not mapped";
    case EXC_FAIL_BAD_MZ: return "bad MZ signature";
    case EXC_FAIL_LFANEW_UNMAPPED: return "e_lfanew not mapped";
    case EXC_FAIL_LFANEW_RANGE: return "e_lfanew out of range";
    case EXC_FAIL_PE_SIG_UNMAPPED: return "PE signature not mapped";
    case EXC_FAIL_BAD_PE_SIG: return "bad PE signature";
    case EXC_FAIL_OPT_UNMAPPED: return "optional header not mapped";
    case EXC_FAIL_NOT_PE32: return "not PE32";
    case EXC_FAIL_DIR_UNMAPPED: return "exception directory not mapped";
    case EXC_FAIL_DIR_EMPTY: return "exception directory empty or out of range";
    default: return "?";
    }
}

static bool exc_table(NcKernel *k)
{
    /* The identity of the loaded image: its PE header and exception
     * directory. The XBE base alone does not identify it — the dashboard
     * and the title both load at 0x10000 — so a title switch re-parses.
     * The table is remembered per image; a table not mapped yet (the
     * .pdata section is demand-loaded) is re-checked on the next dispatch. */
    uint32_t pe = 0, image_base = 0, dir_va = 0, dir_size = 0;
    bool ok = false;
    uint32_t v = 0, e_lfanew = 0, fail_v = 0;
    unsigned fail = EXC_FAIL_NONE;
    if (!k->xbe_base || !grd(k, k->xbe_base + 0x13C, &v) || !v) {
        fail = EXC_FAIL_NO_PE_BASE;
    } else {
        pe = v; /* XBE header +0x13C: PE base */
        if (!grd(k, pe, &v)) {
            fail = EXC_FAIL_PE_UNMAPPED;
        } else if ((v & 0xFFFFu) != 0x5A4Du) {
            /* "MZ" is the low 16 bits of the first dword: a real DOS
             * header starts 4D 5A 90 00 ("MZ" + e_cblp = 0x90), so the
             * dword is 0x00905A4D, never 0x5A4D. Comparing the whole dword
             * made this lookup fail for every title. */
            fail = EXC_FAIL_BAD_MZ;
            fail_v = v;
        } else if (!grd(k, pe + 0x3C, &e_lfanew)) {
            fail = EXC_FAIL_LFANEW_UNMAPPED;
        } else if (e_lfanew > 0x1000) {
            fail = EXC_FAIL_LFANEW_RANGE;
            fail_v = e_lfanew;
        } else if (!grd(k, pe + e_lfanew, &v)) {
            fail = EXC_FAIL_PE_SIG_UNMAPPED;
        } else if (v != 0x00004550u) {
            fail = EXC_FAIL_BAD_PE_SIG;
            fail_v = v;
        } else if (!grd(k, pe + e_lfanew + 24, &v)) {
            fail = EXC_FAIL_OPT_UNMAPPED;
        } else if ((v & 0xFFFF) != 0x10Bu) {
            fail = EXC_FAIL_NOT_PE32;
            fail_v = v;
        } else {
            const uint32_t opt = pe + e_lfanew + 24;
            if (!grd(k, opt + 28, &image_base) || !image_base) {
                image_base = k->xbe_base;
            }
            if (!grd(k, opt + 96 + 3 * 8, &dir_va) || !grd(k, opt + 96 + 3 * 8 + 4, &dir_size)) {
                fail = EXC_FAIL_DIR_UNMAPPED;
            } else if (!dir_va || dir_size < RF_SIZE || dir_size > RF_SIZE * 65536) {
                fail = EXC_FAIL_DIR_EMPTY;
                fail_v = dir_va;
            } else {
                ok = true;
            }
        }
    }
    if (!ok) {
        if (!s_exc_tried || s_exc_for_base != k->xbe_base || s_exc_pe != pe ||
            s_exc_dir_va != dir_va || s_exc_dir_size != dir_size || s_exc_why != fail ||
            s_exc_why_v != fail_v) {
            nc_log("hakuX-native", "seh: no exception directory for the image at %08x (pe %08x): %s (%08x)%s",
                   k->xbe_base, pe, exc_fail_text(fail), fail_v,
                   fail == EXC_FAIL_BAD_MZ && !fail_v
                       ? " (PE header not in the loaded image; x86 SEH handlers do not use HandlerData)"
                       : "");
        }
        s_exc_tried = true;
        s_exc_for_base = k->xbe_base;
        s_exc_pe = pe;
        s_exc_dir_va = dir_va;
        s_exc_dir_size = dir_size;
        s_exc_why = fail;
        s_exc_why_v = fail_v;
        s_exc_table = 0;
        return false;
    }
    if (s_exc_tried && s_exc_for_base == k->xbe_base && s_exc_pe == pe && s_exc_table &&
        s_exc_dir_va == dir_va && s_exc_dir_size == dir_size) {
        return true; /* same image, same table */
    }
    const uint32_t table = image_base + dir_va;
    const uint32_t count = dir_size / RF_SIZE;
    /* The table must be mapped: the .pdata section is demand-loaded, and a
     * dispatch must not read the host reservation where it is not backed. */
    for (uint32_t p = table & ~(NC_PAGE - 1); p < table + count * RF_SIZE; p += NC_PAGE) {
        if (nc_vm_phys(k->vm, p) == UINT32_MAX) {
            nc_log("hakuX-native", "seh: exception table at %08x not mapped", table);
            s_exc_tried = true;
            s_exc_for_base = k->xbe_base;
            s_exc_pe = pe;
            s_exc_table = 0;
            return false;
        }
    }
    s_exc_tried = true;
    s_exc_for_base = k->xbe_base;
    s_exc_pe = pe;
    s_exc_dir_va = dir_va;
    s_exc_dir_size = dir_size;
    s_exc_table = table;
    s_exc_count = count;
    s_exc_image = image_base;
    nc_log("hakuX-native", "seh: exception table: %u entries at %08x (image %08x)", count, table,
           image_base);
    return true;
}

/* The RUNTIME_FUNCTION containing control_pc, as RtlLookupFunctionEntry:
 * 0 when the image has no exception directory, the PC is outside it, or
 * the table is not mapped. *handler_data gets the scope-table VA,
 * *image_base the base the RVAs are relative to. */
static uint32_t lookup_function_entry(NcKernel *k, uint32_t control_pc, uint32_t *handler_data,
                                      uint32_t *image_base)
{
    *handler_data = 0;
    *image_base = k->xbe_base;
    if (!exc_table(k) || control_pc < s_exc_image) {
        return 0;
    }
    *image_base = s_exc_image;
    const uint32_t rva = control_pc - s_exc_image;
    uint32_t lo = 0, hi = s_exc_count; /* entries are sorted by BeginAddress */
    while (lo < hi) {
        const uint32_t mid = lo + (hi - lo) / 2;
        const uint32_t e = s_exc_table + mid * RF_SIZE;
        const uint32_t begin = rd(k, e + RF_BEGIN), end = rd(k, e + RF_END);
        if (rva < begin) {
            hi = mid;
        } else if (rva >= end) {
            lo = mid + 1;
        } else {
            *handler_data = s_exc_image + rd(k, e + RF_HANDLERDATA);
            return e;
        }
    }
    return 0;
}

/* The CONTEXT a dispatch or unwind starts from: the caller's registers,
 * returning to eip with esp. */
static void capture(NcKernel *k, NcFrame *f, uint32_t ctx, uint32_t eip, uint32_t esp)
{
    uint8_t *c = nc_vm_host(k->vm, ctx);
    memset(c, 0, CX_SIZE);
    nc_wr32(c + CX_FLAGS, CONTEXT_FULL);
    nc_wr16(c + CX_FCW, 0x027F);
    nc_wr32(c + CX_MXCSR, 0x1F80);
    nc_wr32(c + CX_EDI, nc_frame_gpr(f, NC_EDI));
    nc_wr32(c + CX_ESI, nc_frame_gpr(f, NC_ESI));
    nc_wr32(c + CX_EBX, nc_frame_gpr(f, NC_EBX));
    nc_wr32(c + CX_EDX, nc_frame_gpr(f, NC_EDX));
    nc_wr32(c + CX_ECX, nc_frame_gpr(f, NC_ECX));
    nc_wr32(c + CX_EAX, nc_frame_gpr(f, NC_EAX));
    nc_wr32(c + CX_EBP, nc_frame_gpr(f, NC_EBP));
    nc_wr32(c + CX_EIP, eip);
    nc_wr32(c + CX_CS, nc_frame_cs(f));
    nc_wr32(c + CX_EFLAGS, nc_frame_eflags(f));
    nc_wr32(c + CX_ESP, esp);
    nc_wr32(c + CX_SS, 0x10);
}

/* NtContinue: the guest runs on from the CONTEXT's control and integer registers. */
static void resume(NcKernel *k, NcFrame *f, uint32_t ctx)
{
    static const struct {
        int reg;
        uint32_t off;
    } regs[] = {{NC_EDI, CX_EDI}, {NC_ESI, CX_ESI}, {NC_EBX, CX_EBX}, {NC_EDX, CX_EDX},
                {NC_ECX, CX_ECX}, {NC_EAX, CX_EAX}, {NC_EBP, CX_EBP}, {NC_ESP, CX_ESP}};
    for (size_t i = 0; i < sizeof(regs) / sizeof(regs[0]); i++) {
        nc_frame_set_gpr(f, regs[i].reg, rd(k, ctx + regs[i].off));
    }
    nc_frame_set_eflags(f, rd(k, ctx + CX_EFLAGS));
    nc_frame_set_eip(f, rd(k, ctx + CX_EIP));
}

/* What a C++ exception throws: the first catchable type's decorated name. */
static const char *cxx_type(NcKernel *k, uint32_t rec, char *buf, size_t len)
{
    snprintf(buf, len, "?");
    if (rd(k, rec + ER_CODE) != CXX_EXCEPTION || rd(k, rec + ER_NPARAMS) < 3) {
        return buf;
    }
    const uint32_t info = rd(k, rec + ER_INFO + 8);
    const uint32_t types = info && nc_vm_phys(k->vm, info) != UINT32_MAX ? rd(k, info + 12) : 0;
    const uint32_t first = types && nc_vm_phys(k->vm, types) != UINT32_MAX && rd(k, types) ? rd(k, types + 4) : 0;
    const uint32_t td = first && nc_vm_phys(k->vm, first) != UINT32_MAX ? rd(k, first + 4) : 0;
    if (td && nc_vm_phys(k->vm, td + 8) != UINT32_MAX) {
        const char *name = nc_vm_host(k->vm, td + 8);
        size_t n = 0;
        while (n + 1 < len && name[n] >= 0x20 && name[n] < 0x7F) {
            buf[n] = name[n];
            n++;
        }
        buf[n] = 0;
    }
    return buf;
}

/* The object a C++ exception throws: its first words, and the text any of
 * them points at (error exceptions carry their message). */
static void log_thrown(NcKernel *k, uint32_t obj)
{
    if (!obj || nc_vm_phys(k->vm, obj) == UINT32_MAX || nc_vm_phys(k->vm, obj + 31) == UINT32_MAX) {
        return;
    }
    char line[400];
    int n = snprintf(line, sizeof(line), "seh:   thrown object %08x:", obj);
    for (unsigned i = 0; i < 8; i++) {
        n += snprintf(line + n, sizeof(line) - (size_t)n, " %08x", rd(k, obj + 4 * i));
    }
    for (unsigned i = 0; i < 8 && n < (int)sizeof(line) - 80; i++) {
        const uint32_t p = rd(k, obj + 4 * i);
        if (p < 0x10000 || nc_vm_phys(k->vm, p) == UINT32_MAX || nc_vm_phys(k->vm, p + 63) == UINT32_MAX) {
            continue;
        }
        const char *s = nc_vm_host(k->vm, p);
        unsigned len = 0;
        while (len < 64 && s[len] >= 0x20 && s[len] < 0x7F) {
            len++;
        }
        if (len >= 4) {
            n += snprintf(line + n, sizeof(line) - (size_t)n, " [%u]\"%.*s\"", i, (int)len, s);
        }
    }
    nc_log("hakuX-native", "%s", line);
}

/* A new level below esp; levels a jump out of a handler left behind go. */
static NcSeh *push_level(NcKernel *k, NcFrame *f, NcThread *t, uint32_t esp)
{
    while (t->nseh && t->seh[t->nseh - 1].base < esp) {
        t->nseh--;
    }
    if (t->nseh == NC_MAX_SEH) {
        nc_kernel_request_stop(k, f, "seh: exceptions nested too deep");
        return NULL;
    }
    NcSeh *l = &t->seh[t->nseh++];
    memset(l, 0, sizeof(*l));
    l->base = (esp - LV_SIZE) & ~15u;
    l->ctx = l->base + LV_CTX;
    return l;
}

static void unhandled(NcKernel *k, NcFrame *f, NcSeh *l, const char *why)
{
    char type[96];
    /* What the handlers were offered, and the last disc file the title
     * asked for that was not there: an unhandled fault right after a
     * missing file is the title dereferencing what that file would have
     * filled, with every handler legitimately declining. */
    nc_log("hakuX-native", "seh: unhandled %08x at %08x, %u parameter(s) [%08x %08x]%s%s",
           rd(k, l->rec + ER_CODE), rd(k, l->rec + ER_ADDRESS), rd(k, l->rec + ER_NPARAMS),
           rd(k, l->rec + ER_INFO), rd(k, l->rec + ER_INFO + 4),
           k->last_disc_missing[0] ? ", last disc file not found: " : "",
           k->last_disc_missing[0] ? k->last_disc_missing : "");
    nc_kernel_request_stop(k, f, "seh: unhandled exception %08x at %08x (%s)%s%s", rd(k, l->rec + ER_CODE),
                           rd(k, l->rec + ER_ADDRESS), why, rd(k, l->rec + ER_CODE) == CXX_EXCEPTION ? ", C++ " : "",
                           rd(k, l->rec + ER_CODE) == CXX_EXCEPTION ? cxx_type(k, l->rec, type, sizeof(type)) : "");
    /* An unhandled exception ends the title, as on the Xbox: with quit set,
     * nativeGetQuit closes the game instead of leaving its last frame
     * frozen on screen. */
    k->quit = true;
}

/* Calls the handler of the level's registration, or ends the level. */
static void step(NcKernel *k, NcFrame *f, NcThread *t)
{
    NcSeh *l = &t->seh[t->nseh - 1];
    if (l->unwind && (l->reg == l->target || (l->reg == CHAIN_END && !l->target))) {
        t->nseh--;
        resume(k, f, l->ctx); /* back from RtlUnwind */
        return;
    }
    if (l->reg == CHAIN_END) {
        if (l->unwind) {
            nc_kernel_request_stop(k, f, "seh: unwind to %08x ran off the chain", l->target);
        } else {
            unhandled(k, f, l, "no handler took it");
        }
        return;
    }
    if (l->unwind && l->target && l->target < l->reg) {
        nc_kernel_request_stop(k, f, "seh: unwind target %08x is below the chain (%08x)", l->target, l->reg);
        return;
    }
    const uint32_t base = rd(k, k->kpcr_va + 4), limit = rd(k, k->kpcr_va + 8);
    if ((l->reg & 3) || l->reg < limit || l->reg + 8 > base) {
        wr(k, l->rec + ER_FLAGS, rd(k, l->rec + ER_FLAGS) | EXCEPTION_STACK_INVALID);
        if (l->unwind) {
            nc_kernel_request_stop(k, f, "seh: registration %08x outside the stack %08x-%08x", l->reg, limit, base);
        } else {
            unhandled(k, f, l, "registration outside the stack");
        }
        return;
    }
    const uint32_t b = l->base;
    /* What the handler will decide on: the registration record's scope
     * table and __try level. __except_handler3/4 read both from here, not
     * from the DispatcherContext, so a decline with a valid HandlerData is
     * only explained by this record — log it while dispatching. The reads
     * are guarded: TryLevel (+12) may sit above the validated part of the
     * record, so an unreadable record logs as such instead of touching
     * unmapped memory. */
    static unsigned s_dispatch_logged;
    if (s_dispatch_logged++ < 64) {
        uint32_t rhandler = 0, rscope = 0, rtry = 0, rebp = 0;
        if (grd(k, l->reg + 4, &rhandler) && grd(k, l->reg + 8, &rscope) &&
            grd(k, l->reg + 12, &rtry)) {
            grd(k, l->reg + 16, &rebp);
            nc_log("hakuX-native", "seh: dispatch reg %08x handler %08x scopetable %08x trylevel %d ebp %08x%s",
                   l->reg, rhandler, rscope, (int32_t)rtry, rebp, l->unwind ? " (unwind)" : "");
            /* The scope entry the handler will judge by: {previous level,
             * filter, handler}. A decline with a real filter here is the
             * title's own __except expression deciding, not the dispatch.
             * A null scope table with a clean decline means the handler is
             * not __except_handler3 (that would dereference the table):
             * a C++ thunk (state at +8) or a custom handler. */
            if (rscope && (int32_t)rtry >= 0 && rtry < 256) {
                uint32_t prev = 0, filter = 0, shandler = 0;
                const uint32_t entry = rscope + rtry * 12;
                if (grd(k, entry, &prev) && grd(k, entry + 4, &filter) && grd(k, entry + 8, &shandler)) {
                    nc_log("hakuX-native", "seh:   scope[%u] prev %d filter %08x handler %08x", rtry,
                           (int32_t)prev, filter, shandler);
                }
            }
        } else {
            nc_log("hakuX-native", "seh: dispatch reg %08x: registration unreadable%s", l->reg,
                   l->unwind ? " (unwind)" : "");
        }
    }
    /* The DISPATCHER_CONTEXT, as RtlpExecuteHandler2 builds it: the
     * function entry of the faulting PC, whose HandlerData is the scope
     * table the C++ handler dispatches on. */
    const uint32_t control_pc = rd(k, l->ctx + CX_EIP);
    uint32_t handler_data = 0, image_base = 0;
    const uint32_t func_entry = lookup_function_entry(k, control_pc, &handler_data, &image_base);
    wr(k, b, k->seh_return_va);
    wr(k, b + 4, l->rec);
    wr(k, b + 8, l->reg);
    wr(k, b + 12, l->ctx);
    wr(k, b + 16, b + LV_DISP);
    wr(k, b + LV_DISP + DC_CONTROLPC, control_pc);
    wr(k, b + LV_DISP + DC_IMAGEBASE, image_base);
    wr(k, b + LV_DISP + DC_FUNCENTRY, func_entry);
    wr(k, b + LV_DISP + DC_ESTABLISHER, l->reg);
    wr(k, b + LV_DISP + DC_CONTEXT, l->ctx);
    wr(k, b + LV_DISP + DC_LANGUAGEHANDLER, rd(k, l->reg + 4));
    wr(k, b + LV_DISP + DC_HANDLERDATA, handler_data);
    wr(k, b + LV_DISP + DC_HISTORYTABLE, 0);
    wr(k, b + LV_DISP + DC_SCOPEINDEX, 0);
    wr(k, b + LV_DISP + DC_FILL0, 0);
    wr(k, b + LV_REG, chain_head(k));
    wr(k, b + LV_REG + 4, l->unwind ? k->seh_collided_va : k->seh_nested_va);
    wr(k, b + LV_REG + 8, l->reg);
    set_chain_head(k, b + LV_REG);
    nc_frame_set_gpr(f, NC_ESP, b);
    nc_frame_set_eip(f, rd(k, l->reg + 4));
}

/* RtlRaiseException(ExceptionRecord): first-chance dispatch from the caller. */
static uint64_t RtlRaiseException(NcKernel *k, NcFrame *f, const uint32_t *a)
{
    NcThread *t = k->current;
    const uint32_t esp = nc_frame_gpr(f, NC_ESP), ret = rd(k, esp);
    NcSeh *l = t ? push_level(k, f, t, esp) : NULL;
    if (!l) {
        return 0;
    }
    l->rec = a[0];
    capture(k, f, l->ctx, ret, esp + 8);
    wr(k, l->rec + ER_ADDRESS, ret);
    l->reg = chain_head(k);
    k->redirected = true;
    static unsigned s_logged;
    if (s_logged++ < 32) {
        char type[96];
        char calls[96];
        nc_kernel_frame_chain(k, f, calls, sizeof(calls));
        nc_log("hakuX-native", "seh: t%u raises %08x at %08x%s%s | frames%s", t->id, rd(k, l->rec + ER_CODE), ret,
               rd(k, l->rec + ER_CODE) == CXX_EXCEPTION ? ", C++ " : "",
               rd(k, l->rec + ER_CODE) == CXX_EXCEPTION ? cxx_type(k, l->rec, type, sizeof(type)) : "", calls);
        if (rd(k, l->rec + ER_CODE) == CXX_EXCEPTION) {
            log_thrown(k, rd(k, l->rec + ER_INFO + 4));
        }
    }
    step(k, f, t);
    return 0;
}

#define STATUS_ACCESS_VIOLATION 0xC0000005u

/* A page fault the title's page-fault handler didn't take, as the Xbox
 * kernel delivers it: KiTrap14 -> MmAccessFault -> KiDispatchException
 * with STATUS_ACCESS_VIOLATION, whose parameters are the access (0 read,
 * 1 write) and the faulting address, and whose address is the faulting
 * instruction. The CONTEXT returns to that instruction, so a handler that
 * returns ExceptionContinueExecution runs it again — as on the Xbox.
 *
 * False when there is no chain to deliver to (the caller takes the fault
 * as before) or the dispatch can't be set up; true when the guest was
 * redirected at its first handler. */
bool nc_seh_raise_page_fault(NcKernel *k, NcFrame *f, uint32_t va, uint32_t eip, bool write)
{
    NcThread *t = k->current;
    if (!t) {
        return false;
    }
    const uint32_t head = chain_head(k);
    if (head == CHAIN_END) {
        return false; /* nothing registered: the fault stays fatal */
    }
    const uint32_t esp = nc_frame_gpr(f, NC_ESP);
    /* The level frame and the record in it land below esp: they must be on
     * mapped stack pages, or the dispatch writes into the guard. The frame
     * is under a page, but it may straddle a page boundary: check both ends. */
    const uint32_t base = (esp - LV_SIZE) & ~15u;
    if (nc_vm_phys(k->vm, base) == UINT32_MAX || nc_vm_phys(k->vm, base + LV_SIZE - 1) == UINT32_MAX) {
        return false;
    }
    NcSeh *l = push_level(k, f, t, esp);
    if (!l) {
        return false;
    }
    /* The record lives in the level frame, above the handler's stack: a
     * nested dispatch below it can't clobber it. */
    l->rec = l->base + LV_FREC;
    uint8_t *r = nc_vm_host(k->vm, l->rec);
    memset(r, 0, ER_SIZE);
    nc_wr32(r + ER_CODE, STATUS_ACCESS_VIOLATION);
    nc_wr32(r + ER_ADDRESS, eip);
    nc_wr32(r + ER_NPARAMS, 2);
    nc_wr32(r + ER_INFO, write ? 1u : 0u);
    nc_wr32(r + ER_INFO + 4, va);
    capture(k, f, l->ctx, eip, esp);
    l->reg = head;
    k->redirected = true;
    k->cr2 = va;
    k->page_faults++;
    static unsigned s_logged;
    if (s_logged++ < 64) {
        char calls[96];
        nc_kernel_frame_chain(k, f, calls, sizeof(calls));
        nc_log("hakuX-native", "seh: t%u raises %08x at %08x (page fault va %08x %s) | frames%s", t->id,
               STATUS_ACCESS_VIOLATION, eip, va, write ? "write" : "read", calls);
    }
    step(k, f, t);
    return true;
}

/* RtlUnwind(TargetFrame, TargetIp, ExceptionRecord, ReturnValue): calls the
 * handlers above TargetFrame to unwind and unlinks them, then returns. */
static uint64_t RtlUnwind(NcKernel *k, NcFrame *f, const uint32_t *a)
{
    NcThread *t = k->current;
    const uint32_t esp = nc_frame_gpr(f, NC_ESP);
    NcSeh *l = t ? push_level(k, f, t, esp) : NULL;
    if (!l) {
        return 0;
    }
    l->unwind = true;
    l->target = a[0];
    capture(k, f, l->ctx, rd(k, esp), esp + 4 + 16);
    wr(k, l->ctx + CX_EAX, a[3]);
    l->rec = a[2];
    if (!l->rec) {
        l->rec = l->base + LV_REC;
        memset(nc_vm_host(k->vm, l->rec), 0, ER_SIZE);
        wr(k, l->rec + ER_CODE, STATUS_UNWIND);
        wr(k, l->rec + ER_ADDRESS, rd(k, esp));
    }
    wr(k, l->rec + ER_FLAGS,
       rd(k, l->rec + ER_FLAGS) | EXCEPTION_UNWINDING | (a[0] ? 0 : EXCEPTION_EXIT_UNWIND));
    l->reg = chain_head(k);
    k->redirected = true;
    step(k, f, t);
    return 0;
}

/* A handler returned to the SEH-return stub with its disposition in EAX. */
static void handler_returned(NcKernel *k, NcFrame *f)
{
    NcThread *t = k->current;
    const uint32_t esp = nc_frame_gpr(f, NC_ESP);
    while (t && t->nseh && t->seh[t->nseh - 1].base + 4 < esp) {
        t->nseh--;
    }
    if (!t || !t->nseh || t->seh[t->nseh - 1].base + 4 != esp) {
        nc_kernel_request_stop(k, f, "seh: a handler returned with no dispatch of its own (esp %08x)", esp);
        return;
    }
    NcSeh *l = &t->seh[t->nseh - 1];
    set_chain_head(k, rd(k, l->base + LV_REG)); /* the kernel's registration goes */
    const uint32_t disp = nc_frame_gpr(f, NC_EAX), reported = rd(k, l->base + LV_NEST);
    static unsigned s_hret_logged;
    if (s_hret_logged++ < 64) {
        nc_log("hakuX-native", "seh: handler %08x returned %u (%s)%s", rd(k, l->reg + 4), disp,
               disp == CONTINUE_EXECUTION ? "continue execution" :
               disp == CONTINUE_SEARCH ? "continue search" :
               disp == NESTED_EXCEPTION ? "nested exception" :
               disp == COLLIDED_UNWIND ? "collided unwind" : "invalid",
               l->unwind ? " (unwind)" : "");
    }
    uint32_t flags = rd(k, l->rec + ER_FLAGS);
    if (!l->unwind) {
        if (l->nested == l->reg) {
            flags &= ~EXCEPTION_NESTED_CALL;
            l->nested = 0;
        }
        switch (disp) {
        case CONTINUE_EXECUTION:
            wr(k, l->rec + ER_FLAGS, flags);
            if (flags & EXCEPTION_NONCONTINUABLE) {
                unhandled(k, f, l, "a handler continued it, but it is noncontinuable");
                return;
            }
            t->nseh--;
            resume(k, f, l->ctx);
            return;
        case CONTINUE_SEARCH:
            break;
        case NESTED_EXCEPTION:
            flags |= EXCEPTION_NESTED_CALL;
            if (reported > l->nested) {
                l->nested = reported;
            }
            break;
        default:
            nc_kernel_request_stop(k, f, "seh: handler at %08x returned disposition %u", rd(k, l->reg + 4), disp);
            return;
        }
        wr(k, l->rec + ER_FLAGS, flags);
        l->reg = rd(k, l->reg);
    } else {
        if (disp == COLLIDED_UNWIND) {
            l->reg = reported;
        } else if (disp != CONTINUE_SEARCH) {
            nc_kernel_request_stop(k, f, "seh: unwind handler at %08x returned disposition %u", rd(k, l->reg + 4),
                                   disp);
            return;
        }
        l->reg = rd(k, l->reg);
        set_chain_head(k, l->reg); /* the frame unwound is unlinked */
    }
    step(k, f, t);
}

/* The kernel's own registrations' handlers (cdecl: ExceptionRecord,
 * EstablisherFrame, ContextRecord, DispatcherContext): during a dispatch, a
 * raise from inside a handler is nested; during an unwind, another unwind
 * reaching it has collided. Either reports the frame being handled. */
static void own_handler(NcKernel *k, NcFrame *f, bool unwind)
{
    const uint32_t esp = nc_frame_gpr(f, NC_ESP);
    const uint32_t rec = rd(k, esp + 4), frame = rd(k, esp + 8), dctx = rd(k, esp + 16);
    const bool unwinding = rd(k, rec + ER_FLAGS) & (EXCEPTION_UNWINDING | EXCEPTION_EXIT_UNWIND);
    uint32_t r = CONTINUE_SEARCH;
    if (unwinding == unwind) {
        /* The reported frame goes in the level's scratch slot past the
         * DISPATCHER_CONTEXT, not in the context itself. */
        wr(k, dctx + DC_SIZE, rd(k, frame + 8));
        r = unwind ? COLLIDED_UNWIND : NESTED_EXCEPTION;
    }
    nc_frame_set_gpr(f, NC_EAX, r);
    nc_frame_set_gpr(f, NC_ESP, esp + 4);
    nc_frame_set_eip(f, rd(k, esp));
}

void nc_seh_stub(NcKernel *k, NcFrame *f, unsigned ordinal)
{
    if (ordinal == NC_KORDINAL_SEH_RETURN) {
        handler_returned(k, f);
    } else {
        own_handler(k, f, ordinal == NC_KORDINAL_SEH_COLLIDED);
    }
}

void nc_seh_register(NcKernel *k)
{
    nc_kernel_impl(k, "RtlRaiseException", RtlRaiseException);
    nc_kernel_impl(k, "RtlUnwind", RtlUnwind);
}
