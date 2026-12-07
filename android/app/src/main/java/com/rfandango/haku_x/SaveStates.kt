package com.rfandango.haku_x

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.rfandango.haku_x.data.SaveStateStore
import java.text.DateFormat
import java.util.Date

/**
 * The running game's savestates (push-buffer mode, native/state): the
 * menu's Save state and Load state over the game's ten slots
 * (SaveStateStore). Saving goes through the core (nativeSaveState, off the
 * UI thread: about a frame and the write); loading starts the core again
 * into the state (RelaunchActivity with the state's path), its frame held
 * meanwhile. Load state's list deletes states too.
 */
class SaveStates(
  private val activity: NativeCoreActivity,
  gameKey: String,
  /** The disc's URI as the game was started (the first states were kept by it). */
  discUri: String?,
  /** Dialogs the game stays stopped under (NativeCoreActivity.showMenuDialog). */
  private val showDialog: (AlertDialog.Builder) -> AlertDialog,
  /** The frame on screen (null: none could be copied). */
  private val captureFrame: ((Bitmap?) -> Unit) -> Unit,
  /** The translucent dialog the slot list opens in (the approved Load state image). */
  private val showSlotsDialog: (AlertDialog.Builder) -> AlertDialog = showDialog,
) {
  private val store = SaveStateStore(activity, gameKey, discUri)

  fun state(slot: Int) = store.state(slot)

  /** The slots for Save state (all of them) or Load state (the saved ones). */
  fun showSlots(save: Boolean) {
    val slots = if (save) (1..SaveStateStore.SLOTS).toMutableList() else store.saved().toMutableList()
    if (slots.isEmpty()) {
      Toast.makeText(activity, R.string.state_none, Toast.LENGTH_SHORT).show()
      return
    }
    val slotAdapter = SlotAdapter(slots, deletable = !save)
    // The dialog, built like the quick menu's panels: translucent dark
    // (alpha 215/255, the game shows faintly through), thin green border,
    // rounded corners — the approved Load state image.
    val content = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      background = GradientDrawable().apply {
        setColor(Color.argb(215, 15, 18, 16))
        cornerRadius = dp(18).toFloat()
        setStroke(dp(1), Color.rgb(48, 112, 58))
      }
      setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    // Title row: the X sphere + "Carregar estado" / "Salvar estado" + X to close.
    var dialog: AlertDialog? = null
    val titleRow = LinearLayout(activity).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    titleRow.addView(NativeCoreActivity.XboxSphereView(activity).apply {
      layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) }
    })
    titleRow.addView(TextView(activity).apply {
      text = activity.getString(if (save) R.string.overlay_menu_save_state else R.string.overlay_menu_load_state)
      setTextColor(Color.WHITE)
      textSize = 20f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    titleRow.addView(TextView(activity).apply {
      text = "✕"
      setTextColor(Color.WHITE)
      textSize = 16f
      gravity = Gravity.CENTER
      background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(16).toFloat()
        setStroke(dp(1), Color.rgb(120, 130, 120))
      }
      setPadding(dp(8), dp(4), dp(8), dp(4))
      isClickable = true
      isFocusable = true
      setOnClickListener { dialog?.dismiss() }
    })
    content.addView(titleRow)
    // Blue glow line under the header (the reference menu's blue edge).
    content.addView(View(activity).apply {
      setBackgroundColor(Color.rgb(61, 123, 255))
      alpha = 0.8f
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)).apply {
      topMargin = dp(8)
      bottomMargin = dp(8)
    })
    // The slot list: a row per slot, the selected one with a green border.
    // Height is fixed from the row count (at most five rows show, the rest scrolls).
    val visible = minOf(slots.size, 5)
    val listView = ListView(activity).apply {
      adapter = slotAdapter
      divider = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
      dividerHeight = dp(8)
      isVerticalScrollBarEnabled = false
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        visible * dp(88) + (visible - 1) * dp(8),
      )
      onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
          slotAdapter.selected = position
          slotAdapter.notifyDataSetChanged()
        }
        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }
      setOnItemClickListener { _, _, i, _ ->
        slotAdapter.selected = i
        slotAdapter.notifyDataSetChanged()
        if (save) save(slots[i]) else load(slots[i])
      }
      /* a controller's X (or Delete) deletes the slot it's on: the row's delete button takes no focus */
      if (!save) {
        setOnKeyListener { _, code, e ->
          val i = selectedItemPosition
          if (code !in DELETE_KEYS || i == AdapterView.INVALID_POSITION) return@setOnKeyListener false
          if (e.action == KeyEvent.ACTION_UP) slotAdapter.delete(slotAdapter.getItem(i))
          true
        }
      }
    }
    content.addView(listView)
    // Footer: the CANCELAR pill, right-aligned.
    val footer = LinearLayout(activity).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END
    }
    footer.addView(TextView(activity).apply {
      text = activity.getString(android.R.string.cancel).uppercase()
      setTextColor(Color.rgb(155, 230, 154))
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      setPadding(dp(16), dp(8), dp(16), dp(8))
      background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), Color.rgb(82, 176, 67))
      }
      isClickable = true
      isFocusable = true
      setOnClickListener { dialog?.dismiss() }
    })
    content.addView(footer, LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(12) })
    dialog = showSlotsDialog(AlertDialog.Builder(activity).setView(content))
    slotAdapter.dialog = dialog
    dialog?.window?.setLayout(
      (activity.resources.displayMetrics.widthPixels * 0.62).toInt(),
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )
    listView.setSelection(0)
    listView.requestFocus()
  }

  fun save(slot: Int) {
    store.prepare()
    val progress = showDialog(
      AlertDialog.Builder(activity)
        .setView(BusyView(activity, activity.getString(R.string.state_saving, slot)).view)
        .setCancelable(false)
    )
    Thread {
      val err = NativeCoreActivity.nativeSaveState(store.state(slot).absolutePath)
      activity.runOnUiThread {
        if (err != null) {
          progress.dismiss()
          showDialog(
            AlertDialog.Builder(activity)
              .setTitle(R.string.state_save_failed_title)
              .setMessage(err)
              .setPositiveButton(android.R.string.ok, null)
          )
          return@runOnUiThread
        }
        /* the frame the state shows: the game stopped on it again */
        captureFrame { frame ->
          Thread {
            if (frame != null) {
              runCatching { store.thumb(slot).outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
            }
            activity.runOnUiThread {
              progress.dismiss()
              Toast.makeText(activity, activity.getString(R.string.state_saved, slot), Toast.LENGTH_SHORT).show()
            }
          }.start()
        }
      }
    }.start()
  }

  fun load(slot: Int) {
    val file = store.state(slot)
    Thread {
      val err = NativeCoreActivity.nativeStateCheck(file.absolutePath)
      activity.runOnUiThread {
        if (err != null) {
          showDialog(
            AlertDialog.Builder(activity)
              .setTitle(R.string.state_load_failed_title)
              .setMessage(err)
              .setPositiveButton(android.R.string.ok, null)
          )
          return@runOnUiThread
        }
        /* the state's frame on screen while the core starts again */
        val held = RelaunchActivity.heldFrame(activity)
        runCatching { store.thumb(slot).copyTo(held, overwrite = true) }.onFailure { held.delete() }
        activity.restartInto(file.absolutePath)
      }
    }.start()
  }

  /** Deletes a slot's state once confirmed; then onDeleted. */
  private fun confirmDelete(slot: Int, onDeleted: () -> Unit) {
    showDialog(
      AlertDialog.Builder(activity)
        .setTitle(R.string.state_delete_title)
        .setMessage(activity.getString(R.string.state_delete_message, slot))
        .setPositiveButton(R.string.state_delete) { _, _ ->
          store.delete(slot)
          onDeleted()
        }
        .setNegativeButton(android.R.string.cancel, null)
    )
  }

  private fun dp(v: Int) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()

  /** A slot: its frame, its number and when it was saved (or empty); Load state's with a delete button. */
  private inner class SlotAdapter(private val slots: MutableList<Int>, private val deletable: Boolean) : BaseAdapter() {
    private val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    var dialog: AlertDialog? = null
    /** The selected row (gamepad navigation / tap): drawn with a green border, like the approved image. */
    var selected = 0

    override fun getCount() = slots.size
    override fun getItem(i: Int) = slots[i]
    override fun getItemId(i: Int) = slots[i].toLong()

    override fun getView(i: Int, convert: View?, parent: ViewGroup?): View {
      val slot = slots[i]
      val pad = dp(8)
      val row = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), pad, dp(8), pad)
        background = GradientDrawable().apply {
          setColor(Color.argb(215, 31, 37, 33))
          cornerRadius = dp(10).toFloat()
          if (i == selected) setStroke(dp(2), Color.rgb(82, 176, 67))
          else setStroke(dp(1), Color.rgb(54, 75, 59))
        }
      }
      val image = ImageView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(dp(96), dp(72))
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(Color.rgb(18, 22, 19))
        store.thumb(slot).takeIf { it.exists() }?.let { f ->
          BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 4 })?.let(::setImageBitmap)
        }
      }
      val file = store.state(slot)
      val text = TextView(activity).apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        setPadding(dp(16), 0, 0, 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(Color.WHITE)
        // Slot name in bold white, date (or "Empty") in light green below it.
        val name = activity.getString(R.string.state_slot, slot)
        val date = if (file.exists()) format.format(Date(file.lastModified())) else activity.getString(R.string.state_empty)
        text = SpannableString("$name\n$date").apply {
          setSpan(StyleSpan(Typeface.BOLD), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
          setSpan(
            ForegroundColorSpan(Color.rgb(155, 230, 154)),
            name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
          )
        }
      }
      row.addView(image)
      row.addView(text)
      if (deletable) {
        row.addView(NativeCoreActivity.MenuIconView(activity, NativeCoreActivity.MenuIconKind.TRASH).apply {
          layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
          contentDescription = activity.getString(R.string.state_delete)
          setPadding(pad, pad, pad, pad)
          isFocusable = false
          setOnClickListener { delete(slot) }
        })
      }
      return row
    }

    fun delete(slot: Int) {
      confirmDelete(slot) {
        slots.remove(slot)
        if (slots.isEmpty()) dialog?.dismiss() else notifyDataSetChanged()
      }
    }
  }

  private companion object {
    val DELETE_KEYS = setOf(KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL)
  }
}
