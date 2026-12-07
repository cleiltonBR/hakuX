#include "hw/xbox/hle/base.h"
#include "hw/xbox/hle/tex/tex_dump.h"

#include <pthread.h>

#define TEX_DUMP_QUEUE_BYTES_LIMIT (64u * 1024u * 1024u)

typedef struct TexDumpItem {
    struct TexDumpItem *next;
    uint32_t id, format, width, height, depth, levels, faces, size;
    uint8_t *pixels;
} TexDumpItem;

static pthread_once_t g_dump_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t g_dump_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_dump_cond = PTHREAD_COND_INITIALIZER;
static pthread_cond_t g_dump_idle = PTHREAD_COND_INITIALIZER;
static TexDumpItem *g_dump_head, *g_dump_tail;
static unsigned g_dump_queued, g_dump_active;
static uint64_t g_dump_pending_bytes;
static pthread_cond_t g_dump_space = PTHREAD_COND_INITIALIZER;
static uint64_t g_dump_submitted, g_dump_saved, g_dump_duplicates, g_dump_failed, g_dump_unsupported, g_dump_backpressure;
static char g_dump_dir[PATH_MAX];
static int g_dump_format = 0; /* 0 DDS, 1 PNG, 2 both */

/* Exact-content deduplication for this dump session. The alias index keeps
 * every guest key usable while only one image payload is stored. */
typedef struct TexDumpSeen {
    struct TexDumpSeen *next;
    uint64_t hash;
    uint32_t id, format, width, height, size, crc;
} TexDumpSeen;
static TexDumpSeen *g_dump_seen;

/* Alias lines already present in texture_aliases.txt (kept across sessions
 * by the session-start dedup below, or written this session). One entry per
 * full 8-field alias key, so the same duplicate is never appended twice. */
typedef struct TexDumpAlias {
    struct TexDumpAlias *next;
    uint32_t aid, aw, ah, af, cid, cw, ch, cf;
} TexDumpAlias;
static TexDumpAlias *g_dump_alias_written;

static bool dump_alias_seen(uint32_t aid, uint32_t aw, uint32_t ah, uint32_t af,
                            uint32_t cid, uint32_t cw, uint32_t ch, uint32_t cf)
{
    for (TexDumpAlias *it = g_dump_alias_written; it; it = it->next) {
        if (it->aid == aid && it->aw == aw && it->ah == ah && it->af == af &&
            it->cid == cid && it->cw == cw && it->ch == ch && it->cf == cf)
            return true;
    }
    return false;
}

static bool dump_alias_remember(uint32_t aid, uint32_t aw, uint32_t ah, uint32_t af,
                                uint32_t cid, uint32_t cw, uint32_t ch, uint32_t cf)
{
    if (dump_alias_seen(aid, aw, ah, af, cid, cw, ch, cf)) return false;
    TexDumpAlias *alias = calloc(1, sizeof(*alias));
    if (!alias) return false;
    alias->aid = aid; alias->aw = aw; alias->ah = ah; alias->af = af;
    alias->cid = cid; alias->cw = cw; alias->ch = ch; alias->cf = cf;
    alias->next = g_dump_alias_written;
    g_dump_alias_written = alias;
    return true;
}

/* Session start: drop repeated lines from the alias index, keeping the
 * first occurrence of each key (and any unparseable line verbatim), and
 * remember the kept keys so this session never appends them again. The
 * index is rewritten only when a duplicate was dropped, via a temp file
 * in the same dir, so a failure leaves the original untouched. */
static void dump_alias_dedup_file(void)
{
    char path[PATH_MAX], tmp_path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/texture_aliases.txt", g_dump_dir) >= (int)sizeof(path) ||
        snprintf(tmp_path, sizeof(tmp_path), "%s/.texture_aliases.txt.tmp", g_dump_dir) >= (int)sizeof(tmp_path))
        return;
    FILE *in = fopen(path, "r");
    if (!in) return;
    FILE *out = fopen(tmp_path, "w");
    if (!out) { fclose(in); return; }
    unsigned dropped = 0;
    char line[256];
    while (fgets(line, sizeof(line), in)) {
        uint32_t aid, aw, ah, af, cid, cw, ch, cf;
        if (sscanf(line, "%x %ux%u f%x %x %ux%u f%x",
                   &aid, &aw, &ah, &af, &cid, &cw, &ch, &cf) != 8) {
            fputs(line, out);
            continue;
        }
        if (dump_alias_seen(aid, aw, ah, af, cid, cw, ch, cf)) {
            dropped++;
            continue;
        }
        dump_alias_remember(aid, aw, ah, af, cid, cw, ch, cf);
        fprintf(out, "%08x %ux%u f%x %08x %ux%u f%x\n",
                aid, aw, ah, af, cid, cw, ch, cf);
    }
    fclose(in);
    if (fclose(out)) { remove(tmp_path); return; }
    if (dropped) rename(tmp_path, path);
    else remove(tmp_path);
    if (dropped)
        fprintf(stderr, "hakuX texture dump: alias index deduped, %u repeated lines dropped\n", dropped);
}

static uint32_t png_crc32(const uint8_t *p, size_t n)
{
    uint32_t c = 0xffffffffu;
    while (n--) {
        c ^= *p++;
        for (unsigned k = 0; k < 8; ++k)
            c = (c >> 1) ^ (0xedb88320u & (uint32_t)-(int32_t)(c & 1));
    }
    return c ^ 0xffffffffu;
}

static void put_be32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v;
}

static bool png_chunk(FILE *f, const char type[4], const uint8_t *data, uint32_t size)
{
    uint8_t word[4];
    put_be32(word, size);
    if (fwrite(word, 1, 4, f) != 4 || fwrite(type, 1, 4, f) != 4) return false;
    if (size && fwrite(data, 1, size, f) != size) return false;
    uint32_t crc = png_crc32((const uint8_t *)type, 4);
    if (size) {
        /* CRC over type + data without allocating a combined buffer. */
        uint32_t c = 0xffffffffu;
        for (unsigned part = 0; part < 2; ++part) {
            const uint8_t *p = part ? data : (const uint8_t *)type;
            size_t n = part ? size : 4;
            while (n--) {
                c ^= *p++;
                for (unsigned k = 0; k < 8; ++k)
                    c = (c >> 1) ^ (0xedb88320u & (uint32_t)-(int32_t)(c & 1));
            }
        }
        crc = c ^ 0xffffffffu;
    }
    put_be32(word, crc);
    return fwrite(word, 1, 4, f) == 4;
}

static void color565(uint16_t c, uint8_t *rgba)
{
    rgba[0] = (uint8_t)((((c >> 11) & 31) * 255 + 15) / 31);
    rgba[1] = (uint8_t)((((c >> 5) & 63) * 255 + 31) / 63);
    rgba[2] = (uint8_t)(((c & 31) * 255 + 15) / 31);
    rgba[3] = 255;
}

static void decode_dxt_block(const uint8_t *b, uint32_t fmt, uint8_t out[16][4])
{
    uint16_t c0 = (uint16_t)(b[0] | (b[1] << 8));
    uint16_t c1 = (uint16_t)(b[2] | (b[3] << 8));
    uint8_t colors[4][4];
    color565(c0, colors[0]); color565(c1, colors[1]);
    if (c0 > c1 || fmt != 0x0C) {
        for (int k = 0; k < 3; ++k) {
            colors[2][k] = (uint8_t)((2 * colors[0][k] + colors[1][k]) / 3);
            colors[3][k] = (uint8_t)((colors[0][k] + 2 * colors[1][k]) / 3);
        }
        colors[2][3] = colors[3][3] = 255;
    } else {
        for (int k = 0; k < 3; ++k) colors[2][k] = (uint8_t)((colors[0][k] + colors[1][k]) / 2);
        colors[2][3] = 255;
        memset(colors[3], 0, 4);
    }
    uint32_t indices = (uint32_t)b[4] | ((uint32_t)b[5] << 8) |
                       ((uint32_t)b[6] << 16) | ((uint32_t)b[7] << 24);
    uint8_t alpha[16];
    memset(alpha, 255, sizeof(alpha));
    if (fmt == 0x0E) {
        uint64_t bits = 0;
        for (int i = 0; i < 8; ++i) bits |= (uint64_t)b[8 + i] << (8 * i);
        for (int i = 0; i < 16; ++i) alpha[i] = (uint8_t)(((bits >> (4 * i)) & 15) * 17);
    } else if (fmt == 0x0F) {
        uint8_t a0 = b[8], a1 = b[9];
        uint8_t at[8]; at[0] = a0; at[1] = a1;
        if (a0 > a1) {
            for (int i = 1; i <= 6; ++i) at[i + 1] = (uint8_t)(((7 - i) * a0 + i * a1) / 7);
        } else {
            for (int i = 1; i <= 4; ++i) at[i + 1] = (uint8_t)(((5 - i) * a0 + i * a1) / 5);
            at[6] = 0; at[7] = 255;
        }
        uint64_t abits = 0;
        for (int i = 0; i < 6; ++i) abits |= (uint64_t)b[10 + i] << (8 * i);
        for (int i = 0; i < 16; ++i) alpha[i] = at[(abits >> (3 * i)) & 7];
    }
    for (int i = 0; i < 16; ++i) {
        memcpy(out[i], colors[(indices >> (2 * i)) & 3], 4);
        out[i][3] = alpha[i];
    }
}

static bool texture_rgba(const TexDumpItem *item, uint8_t **result)
{
    size_t count = (size_t)item->width * item->height;
    if (!item->width || !item->height || count > SIZE_MAX / 4) return false;
    uint8_t *rgba = malloc(count * 4);
    if (!rgba) return false;
    if (item->format == 0x06 || item->format == 0x12) {
        if (count > item->size / 4) { free(rgba); return false; }
        for (size_t i = 0; i < count; ++i) {
            const uint8_t *s = item->pixels + i * 4;
            rgba[i*4] = s[2]; rgba[i*4+1] = s[1];
            rgba[i*4+2] = s[0]; rgba[i*4+3] = s[3];
        }
    } else {
        uint32_t bw = (item->width + 3) / 4, bh = (item->height + 3) / 4;
        uint32_t bytes = item->format == 0x0C ? 8 : 16;
        if ((size_t)bw * bh > item->size / bytes) { free(rgba); return false; }
        for (uint32_t by = 0; by < bh; ++by) for (uint32_t bx = 0; bx < bw; ++bx) {
            uint8_t block[16][4];
            decode_dxt_block(item->pixels + ((size_t)by * bw + bx) * bytes, item->format, block);
            for (uint32_t y = 0; y < 4; ++y) for (uint32_t x = 0; x < 4; ++x) {
                uint32_t px = bx * 4 + x, py = by * 4 + y;
                if (px < item->width && py < item->height)
                    memcpy(rgba + ((size_t)py * item->width + px) * 4, block[y*4+x], 4);
            }
        }
    }
    *result = rgba;
    return true;
}

static bool dump_write_png(const TexDumpItem *item)
{
    uint8_t *rgba = NULL;
    if (!texture_rgba(item, &rgba)) return false;
    size_t row = (size_t)item->width * 4 + 1;
    if (row > SIZE_MAX / item->height) { free(rgba); return false; }
    size_t raw_size = row * item->height;
    uint8_t *raw = malloc(raw_size);
    if (!raw) { free(rgba); return false; }
    for (uint32_t y = 0; y < item->height; ++y) {
        raw[(size_t)y * row] = 0;
        memcpy(raw + (size_t)y * row + 1, rgba + (size_t)y * item->width * 4, (size_t)item->width * 4);
    }
    free(rgba);

    /* RFC 1950 zlib stream containing RFC 1951 uncompressed DEFLATE blocks. */
    size_t blocks = (raw_size + 65534) / 65535;
    if (raw_size > SIZE_MAX - blocks * 5 - 6) { free(raw); return false; }
    size_t zsize = 2 + blocks * 5 + raw_size + 4;
    uint8_t *z = malloc(zsize);
    if (!z) { free(raw); return false; }
    size_t zi = 0, ri = 0;
    z[zi++] = 0x78; z[zi++] = 0x01;
    while (ri < raw_size) {
        uint16_t len = (uint16_t)MIN((size_t)65535, raw_size - ri);
        z[zi++] = (ri + len == raw_size) ? 1 : 0;
        z[zi++] = (uint8_t)len; z[zi++] = (uint8_t)(len >> 8);
        uint16_t inv = (uint16_t)~len;
        z[zi++] = (uint8_t)inv; z[zi++] = (uint8_t)(inv >> 8);
        memcpy(z + zi, raw + ri, len); zi += len; ri += len;
    }
    uint32_t a = 1, b = 0;
    for (size_t i = 0; i < raw_size; ++i) { a = (a + raw[i]) % 65521; b = (b + a) % 65521; }
    put_be32(z + zi, (b << 16) | a); zi += 4;
    free(raw);

    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/tex_%08x_%ux%u_f%x.png",
                     g_dump_dir, item->id, item->width, item->height, item->format);
    if (n <= 0 || (size_t)n >= sizeof(path)) { free(z); return false; }
    FILE *f = fopen(path, "wb");
    if (!f) { free(z); return false; }
    static const uint8_t sig[8] = {137,80,78,71,13,10,26,10};
    uint8_t ihdr[13] = {0};
    put_be32(ihdr, item->width); put_be32(ihdr+4, item->height);
    ihdr[8] = 8; ihdr[9] = 6;
    bool ok = fwrite(sig, 1, 8, f) == 8 &&
              png_chunk(f, "IHDR", ihdr, sizeof(ihdr)) &&
              png_chunk(f, "IDAT", z, (uint32_t)zi) &&
              png_chunk(f, "IEND", NULL, 0);
    if (fclose(f)) ok = false;
    free(z);
    return ok;
}

static bool dump_write_dds(const TexDumpItem *item)
{
    uint32_t h[31] = {0};
    h[0] = 124; h[1] = 0x1007;
    if (item->levels > 1) h[1] |= 0x20000;
    if (item->depth > 1) h[1] |= 0x800000;
    h[2] = item->height; h[3] = item->width; h[5] = item->depth > 1 ? item->depth : 0; h[6] = item->levels;
    h[18] = 32; h[19] = 0x4;
    if (item->format == 0x0C || item->format == 0x0E || item->format == 0x0F) {
        uint32_t bb = item->format == 0x0C ? 8u : 16u;
        h[1] |= 0x80000; h[4] = ((item->width+3)/4)*((item->height+3)/4)*bb;
        h[20] = item->format == 0x0C ? 0x31545844 : item->format == 0x0E ? 0x33545844 : 0x35545844;
    } else {
        h[1] |= 8; h[4] = item->width*4; h[19] = 0x41; h[21] = 32;
        h[22] = 0x00ff0000; h[23] = 0x0000ff00; h[24] = 0x000000ff; h[25] = 0xff000000;
    }
    h[26] = 0x1000;
    if (item->levels > 1) h[26] |= 0x8 | 0x400000;
    if (item->depth > 1) h[26] |= 0x200000;
    if (item->faces == 6) { h[26] |= 0x8 | 0x400; h[27] = 0xFE00; }
    h[28] = item->depth > 1 ? 0x200000 : 0;
    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/tex_%08x_%ux%u_f%x.dds", g_dump_dir, item->id, item->width, item->height, item->format);
    if (n <= 0 || (size_t)n >= sizeof(path)) return false;
    FILE *f = fopen(path, "wb"); if (!f) return false;
    bool ok = fwrite("DDS ", 1, 4, f) == 4 && fwrite(h, sizeof(h), 1, f) == 1 &&
              fwrite(item->pixels, 1, item->size, f) == item->size;
    if (fclose(f)) ok = false;
    return ok;
}

/* Content fingerprint shared with the custom-texture loader (see
 * tex_dump.h): FNV-1a over the format, dimensions and every pixel byte,
 * plus CRC32 over the pixels. The meta words are hashed as three uint32
 * values, exactly as dump_hash64 did before this refactor. */
void hle_tex_content_hash(uint32_t format, uint32_t width, uint32_t height,
                         const void *pixels, uint32_t size,
                         uint64_t *hash_out, uint32_t *crc_out)
{
    uint64_t hash = UINT64_C(14695981039346656037);
    uint32_t meta[3] = { format, width, height };
    const uint8_t *m = (const uint8_t *)meta;
    for (size_t i = 0; i < sizeof(meta); ++i) {
        hash ^= m[i];
        hash *= UINT64_C(1099511628211);
    }
    const uint8_t *p = (const uint8_t *)pixels;
    for (uint32_t i = 0; i < size; ++i) {
        hash ^= p[i];
        hash *= UINT64_C(1099511628211);
    }
    if (hash_out) *hash_out = hash;
    if (crc_out) *crc_out = png_crc32(pixels, size);
}

static uint64_t dump_hash64(const TexDumpItem *item)
{
    /* FNV-1a is used only as a fast bucket key; equality is confirmed by
     * dimensions and byte size to make accidental matches negligible. */
    uint64_t hash = 0;
    hle_tex_content_hash(item->format, item->width, item->height,
                         item->pixels, item->size, &hash, NULL);
    return hash;
}

static bool dump_find_duplicate(const TexDumpItem *item, uint32_t *canonical_id,
                                 uint32_t *canonical_format, uint32_t *canonical_width,
                                 uint32_t *canonical_height)
{
    const uint64_t hash = dump_hash64(item);
    const uint32_t crc = png_crc32(item->pixels, item->size);
    for (TexDumpSeen *it = g_dump_seen; it; it = it->next) {
        if (it->hash == hash && it->crc == crc &&
            it->format == item->format && it->width == item->width &&
            it->height == item->height && it->size == item->size) {
            *canonical_id = it->id;
            *canonical_format = it->format;
            *canonical_width = it->width;
            *canonical_height = it->height;
            return true;
        }
    }
    return false;
}

static bool dump_remember(const TexDumpItem *item, uint64_t *hash_out, uint32_t *crc_out)
{
    TexDumpSeen *seen = calloc(1, sizeof(*seen));
    if (!seen) return false;
    seen->hash = dump_hash64(item);
    seen->crc = png_crc32(item->pixels, item->size);
    seen->id = item->id; seen->format = item->format;
    seen->width = item->width; seen->height = item->height; seen->size = item->size;
    seen->next = g_dump_seen;
    g_dump_seen = seen;
    if (hash_out) *hash_out = seen->hash;
    if (crc_out) *crc_out = seen->crc;
    return true;
}

static void dump_write_alias(const TexDumpItem *item, uint32_t id, uint32_t format,
                             uint32_t width, uint32_t height)
{
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/texture_aliases.txt", g_dump_dir) >= (int)sizeof(path))
        return;
    FILE *f = fopen(path, "a");
    if (!f) return;
    fprintf(f, "%08x %ux%u f%x %08x %ux%u f%x\n",
            item->id, item->width, item->height, item->format,
            id, width, height, format);
    fclose(f);
}

/* Content-hash index (texture_hashes.txt in the dump dir). One line per
 * dumped texture key: "<id> <w>x<h> f<fmt> <hash64 hex> <crc32 hex>",
 * where <id> is the texture's guest data address (see
 * hle_draw_tex_define in pbres.c) — stable across sessions and savestate
 * loads, unlike the host object id it replaced.
 *
 * Why this exists: the dump filename (and the custom PNG that takes its
 * name) is keyed by guest address + dimensions + format, so two different
 * surfaces can still share one name — guest memory is reused, or
 * identical bytes at dump time made one an alias of the other. The user
 * then edits one PNG and it lands on both surfaces (a floor texture on
 * a wall). The loader imports this index with the custom PNGs and only
 * applies a replacement when the original texture's current content
 * hash matches the hash recorded for that file at dump time. A missing
 * index (old dumps, community HD packs) keeps the previous filename-only
 * behaviour, so nothing already shipped breaks. Duplicates get no line
 * of their own: the canonical texture's line is the content hash, and
 * the loader checks the alias target's line. */
typedef struct TexDumpHash {
    struct TexDumpHash *next;
    uint32_t id, format, width, height;
    uint64_t hash;
    uint32_t crc;
} TexDumpHash;
static TexDumpHash *g_dump_hash_written;

static bool dump_hash_seen(uint32_t id, uint32_t format, uint32_t width, uint32_t height,
                           uint64_t hash, uint32_t crc)
{
    for (TexDumpHash *it = g_dump_hash_written; it; it = it->next) {
        if (it->id == id && it->format == format && it->width == width &&
            it->height == height && it->hash == hash && it->crc == crc)
            return true;
    }
    return false;
}

static bool dump_hash_remember(uint32_t id, uint32_t format, uint32_t width, uint32_t height,
                               uint64_t hash, uint32_t crc)
{
    if (dump_hash_seen(id, format, width, height, hash, crc)) return false;
    TexDumpHash *entry = calloc(1, sizeof(*entry));
    if (!entry) return false;
    entry->id = id; entry->format = format; entry->width = width; entry->height = height;
    entry->hash = hash; entry->crc = crc;
    entry->next = g_dump_hash_written;
    g_dump_hash_written = entry;
    return true;
}

static void dump_write_hash(uint32_t id, uint32_t format, uint32_t width, uint32_t height,
                            uint64_t hash, uint32_t crc)
{
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/texture_hashes.txt", g_dump_dir) >= (int)sizeof(path))
        return;
    FILE *f = fopen(path, "a");
    if (!f) return;
    fprintf(f, "%08x %ux%u f%x %016llx %08x\n",
            id, width, height, format, (unsigned long long)hash, crc);
    fclose(f);
}

/* Session start: collapse the hash index to one line per key, keeping the
 * LAST occurrence (the freshest dump wins: a texture dumped blank and
 * filled later must be recorded with its filled content). Unparseable
 * lines are kept verbatim. Rewrites only when a repeated key was dropped,
 * via a temp file in the same dir, so a failure leaves the original
 * untouched. The kept entries are remembered so this session never appends
 * them again. */
static void dump_hash_dedup_file(void)
{
    char path[PATH_MAX], tmp_path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/texture_hashes.txt", g_dump_dir) >= (int)sizeof(path) ||
        snprintf(tmp_path, sizeof(tmp_path), "%s/.texture_hashes.txt.tmp", g_dump_dir) >= (int)sizeof(tmp_path))
        return;
    FILE *in = fopen(path, "r");
    if (!in) return;
    /* Pass 1: remember every entry, last occurrence winning per key, and
     * keep unparseable lines aside to write them back verbatim. */
    unsigned dropped = 0;
    char *kept_raw = NULL;
    size_t kept_raw_len = 0, kept_raw_cap = 0;
    char line[256];
    while (fgets(line, sizeof(line), in)) {
        uint32_t id, w, h, fmt, crc;
        unsigned long long hash;
        if (sscanf(line, "%x %ux%u f%x %llx %x", &id, &w, &h, &fmt, &hash, &crc) != 6) {
            size_t len = strlen(line);
            if (kept_raw_len + len + 1 > kept_raw_cap) {
                size_t ncap = (kept_raw_len + len + 1) * 2 + 64;
                char *nbuf = realloc(kept_raw, ncap);
                if (!nbuf) { free(kept_raw); fclose(in); return; }
                kept_raw = nbuf;
                kept_raw_cap = ncap;
            }
            memcpy(kept_raw + kept_raw_len, line, len);
            kept_raw_len += len;
            kept_raw[kept_raw_len] = 0;
            continue;
        }
        TexDumpHash *found = NULL;
        for (TexDumpHash *it = g_dump_hash_written; it; it = it->next) {
            if (it->id == id && it->format == fmt && it->width == w && it->height == h) {
                found = it;
                break;
            }
        }
        if (found) {
            found->hash = hash;
            found->crc = crc;
            dropped++;
            continue;
        }
        dump_hash_remember(id, fmt, w, h, hash, crc);
    }
    fclose(in);
    if (!dropped) { free(kept_raw); return; }
    /* Pass 2: one line per key with the freshest hash, raw lines first. */
    FILE *out = fopen(tmp_path, "w");
    if (!out) { free(kept_raw); return; }
    if (kept_raw_len) fwrite(kept_raw, 1, kept_raw_len, out);
    free(kept_raw);
    for (TexDumpHash *it = g_dump_hash_written; it; it = it->next) {
        fprintf(out, "%08x %ux%u f%x %016llx %08x\n",
                it->id, it->width, it->height, it->format,
                (unsigned long long)it->hash, it->crc);
    }
    if (fclose(out)) { remove(tmp_path); return; }
    rename(tmp_path, path);
    fprintf(stderr, "hakuX texture dump: hash index deduped, %u repeated lines dropped\n", dropped);
}

static void *tex_dump_worker(void *unused)
{
    (void)unused;
    for (;;) {
        pthread_mutex_lock(&g_dump_lock);
        while (!g_dump_head) pthread_cond_wait(&g_dump_cond, &g_dump_lock);
        TexDumpItem *item = g_dump_head; g_dump_head = item->next;
        if (!g_dump_head) g_dump_tail = NULL;
        g_dump_queued--; g_dump_active++;
        pthread_mutex_unlock(&g_dump_lock);
        uint32_t canonical_id=0, canonical_format=0, canonical_width=0, canonical_height=0;
        pthread_mutex_lock(&g_dump_lock);
        bool duplicate = dump_find_duplicate(item, &canonical_id, &canonical_format,
                                              &canonical_width, &canonical_height);
        pthread_mutex_unlock(&g_dump_lock);
        bool ok = true;
        if (duplicate) {
            /* Append the alias once per key: repeats across sessions were
             * already deduped at session start and remembered above. */
            pthread_mutex_lock(&g_dump_lock);
            bool write_alias = !dump_alias_seen(item->id, item->width, item->height, item->format,
                                                canonical_id, canonical_width, canonical_height,
                                                canonical_format);
            if (write_alias)
                dump_alias_remember(item->id, item->width, item->height, item->format,
                                    canonical_id, canonical_width, canonical_height,
                                    canonical_format);
            pthread_mutex_unlock(&g_dump_lock);
            if (write_alias)
                dump_write_alias(item, canonical_id, canonical_format, canonical_width, canonical_height);
            g_dump_duplicates++;
        } else {
            if (g_dump_format != 1) ok = dump_write_dds(item);
            if (g_dump_format != 0) ok = dump_write_png(item) && ok;
            if (ok) {
                /* Record this texture's content hash, so a custom PNG
                 * named after it is only applied when the original still
                 * holds the same content (see texture_hashes.txt). */
                uint64_t hash = 0;
                uint32_t crc = 0;
                pthread_mutex_lock(&g_dump_lock);
                bool remembered = dump_remember(item, &hash, &crc);
                bool write_hash = remembered &&
                    !dump_hash_seen(item->id, item->format, item->width, item->height, hash, crc);
                if (write_hash)
                    dump_hash_remember(item->id, item->format, item->width, item->height, hash, crc);
                pthread_mutex_unlock(&g_dump_lock);
                if (!remembered) ok = false;
                if (ok && write_hash)
                    dump_write_hash(item->id, item->format, item->width, item->height, hash, crc);
            }
            if (ok) g_dump_saved++;
        }
        if (!ok) {
            g_dump_failed++;
            fprintf(stderr, "hakuX texture dump: failed to persist texture %08x\\n", item->id);
        }
        uint32_t completed_size = item->size;
        free(item->pixels); free(item);
        pthread_mutex_lock(&g_dump_lock);
        g_dump_active--;
        g_dump_pending_bytes -= completed_size;
        if (!g_dump_queued && !g_dump_active) pthread_cond_broadcast(&g_dump_idle);
        pthread_cond_broadcast(&g_dump_space);
        pthread_mutex_unlock(&g_dump_lock);
    }
    return NULL;
}

static void tex_dump_start(void)
{
    const char *dir = getenv("HAKUX_TEXTURE_DUMP_DIR");
    const char *fmt = getenv("HAKUX_TEXTURE_DUMP_FORMAT");
    if (fmt && !strcmp(fmt, "png")) g_dump_format = 1;
    else if (fmt && !strcmp(fmt, "both")) g_dump_format = 2;
    if (!dir || !dir[0]) return;
    if (snprintf(g_dump_dir, sizeof(g_dump_dir), "%s", dir) >= (int)sizeof(g_dump_dir)) { g_dump_dir[0] = 0; return; }
    dump_alias_dedup_file();
    dump_hash_dedup_file();
    pthread_t thread;
    if (pthread_create(&thread, NULL, tex_dump_worker, NULL)) { g_dump_dir[0] = 0; return; }
    pthread_detach(thread);
}

bool hle_tex_dump_submit(uint32_t id, uint32_t format, uint32_t width, uint32_t height,
                         uint32_t depth, uint32_t levels, uint32_t faces,
                         const void *pixels, uint32_t size)
{
    pthread_once(&g_dump_once, tex_dump_start);
    if (!g_dump_dir[0] || !pixels || !size || !width || !height) return false;
    if (format != 0x0C && format != 0x0E && format != 0x0F && format != 0x06 && format != 0x12) {
        pthread_mutex_lock(&g_dump_lock);
        g_dump_unsupported++;
        pthread_mutex_unlock(&g_dump_lock);
        return false;
    }
    TexDumpItem *item = calloc(1, sizeof(*item)); if (!item) return false;
    item->pixels = malloc(size); if (!item->pixels) { free(item); return false; }
    memcpy(item->pixels, pixels, size);
    item->id=id; item->format=format; item->width=width; item->height=height;
    item->depth=depth; item->levels=levels; item->faces=faces; item->size=size;
    pthread_mutex_lock(&g_dump_lock);
    /* Back-pressure instead of silently dropping a texture when the worker
     * falls behind. A single oversized texture is allowed when the queue is empty. */
    while (g_dump_pending_bytes &&
           (g_dump_pending_bytes > TEX_DUMP_QUEUE_BYTES_LIMIT ||
            size > TEX_DUMP_QUEUE_BYTES_LIMIT - MIN(g_dump_pending_bytes,
                                                     (uint64_t)TEX_DUMP_QUEUE_BYTES_LIMIT))) {
        g_dump_backpressure++;
        pthread_cond_wait(&g_dump_space, &g_dump_lock);
    }
    if (g_dump_tail) g_dump_tail->next=item; else g_dump_head=item;
    g_dump_tail=item; g_dump_queued++; g_dump_pending_bytes += size; g_dump_submitted++;
    pthread_cond_signal(&g_dump_cond);
    if ((g_dump_submitted & 63u) == 0)
        fprintf(stderr, "hakuX texture dump: submitted=%llu saved=%llu duplicate=%llu failed=%llu unsupported=%llu waits=%llu\\n",
                (unsigned long long)g_dump_submitted, (unsigned long long)g_dump_saved,
                (unsigned long long)g_dump_duplicates, (unsigned long long)g_dump_failed,
                (unsigned long long)g_dump_unsupported, (unsigned long long)g_dump_backpressure);
    pthread_mutex_unlock(&g_dump_lock); return true;
}

void hle_tex_dump_flush(void)
{
    pthread_once(&g_dump_once, tex_dump_start);
    if (!g_dump_dir[0]) return;
    pthread_mutex_lock(&g_dump_lock);
    while (g_dump_queued || g_dump_active) pthread_cond_wait(&g_dump_idle, &g_dump_lock);
    pthread_mutex_unlock(&g_dump_lock);
}

