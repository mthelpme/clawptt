package com.clawptt

import android.app.Dialog
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Themed replacements for stock Material AlertDialogs so every popup matches the openclaw look —
 * a dark rounded [Ui.card] surface, Figtree type, Claw-Red pill buttons. Covers the settings
 * pickers/inputs and the chat page's conversation switcher, answer menu, and delete confirm.
 */
object Dialogs {

    /** A tappable row. `onTap` is the trailing lambda; `onLong` optional (e.g. delete a thread). */
    data class Item(
        val label: String,
        val marked: Boolean = false,          // e.g. the current selection / active conversation
        val onLong: (() -> Unit)? = null,
        val onTap: () -> Unit,
    )

    /** Long-edge cap for the on-screen copy; the saved file is always the untouched original. */
    private const val VIEWER_MAX_PX = 2048
    private const val MAX_ZOOM = 6f

    private fun C(c: Context, id: Int) = Ui.col(c, id)
    private fun dp(c: Context, v: Float) = Ui.dp(c, v)
    private fun TextView.sp(v: Float) = setTextSize(TypedValue.COMPLEX_UNIT_SP, v)

    private fun shell(ctx: Context): Pair<Dialog, LinearLayout> {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.card(ctx, C(ctx, R.color.oc_surface), 20f).apply {
                setStroke(dp(ctx, 1.5f), C(ctx, R.color.oc_stroke))
            }
            setPadding(dp(ctx, 22f), dp(ctx, 20f), dp(ctx, 22f), dp(ctx, 16f))
        }
        val dialog = Dialog(ctx).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(col)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout((ctx.resources.displayMetrics.widthPixels * 0.86f).toInt(), WRAP_CONTENT)
                setDimAmount(0.6f)
            }
        }
        return dialog to col
    }

    /** Full-screen tap-to-enlarge image viewer (tap anywhere or Back to dismiss). */
    /**
     * Full-screen viewer: the original FIT_CENTER image, plus pinch-to-zoom and drag-to-pan, and a
     * Save button that copies the picture into the device gallery so it can be shared.
     *
     * Zoom rides on the view's own scaleX/scaleY rather than replacing the scale type with a matrix.
     * That is the whole point: FIT_CENTER still decides how the picture is first laid out, exactly
     * as it did before zoom existed, so there is no way for the gesture code to leave it opening at
     * 1:1. Zoom only ever multiplies a fit that is already correct.
     *
     * The bitmap is sampled down to [VIEWER_MAX_PX] on its long edge — full-size decoding of an
     * agent-generated PNG is a real OOM risk on this device. The *saved* file is always the
     * untouched original, copied byte-for-byte from disk.
     */
    fun image(ctx: Context, path: String) {
        val bmp = decodeSampled(path, VIEWER_MAX_PX) ?: return
        val iv = ImageView(ctx).apply {
            setImageBitmap(bmp); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val frame = FrameLayout(ctx).apply {
            setBackgroundColor(Color.parseColor("#EE000000"))
            addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                val m = dp(ctx, 8f); setMargins(m, m, m, m); gravity = Gravity.CENTER
            })
        }
        val dialog = Dialog(ctx).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(frame)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(MATCH_PARENT, MATCH_PARENT); setDimAmount(0.9f)
            }
        }

        val save = TextView(ctx).apply {
            text = "Save"
            typeface = Ui.figtreeSemibold(ctx); sp(12f); setTextColor(Color.WHITE)
            background = Ui.pill(Color.parseColor("#CC1A1A1A"))
            setPadding(dp(ctx, 14f), dp(ctx, 6f), dp(ctx, 14f), dp(ctx, 6f))
            setOnClickListener { v ->
                v.isEnabled = false
                if (saveToGallery(ctx, path)) {
                    text = "Saved"
                    Toast.makeText(ctx, "Saved to Gallery", Toast.LENGTH_SHORT).show()
                } else {
                    text = "Save"; v.isEnabled = true
                    Toast.makeText(ctx, "Couldn't save to Gallery", Toast.LENGTH_SHORT).show()
                }
            }
        }
        frame.addView(save, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = dp(ctx, 14f)
        })

        frame.setOnClickListener { dialog.dismiss() }      // taps outside the picture, as before
        attachZoom(iv) { dialog.dismiss() }
        dialog.show()
    }

    /**
     * Pinch-to-zoom and drag-to-pan on [iv], as view transforms over its existing FIT_CENTER layout.
     *
     * Pan is clamped to the picture's own edges so it can never be dragged off into empty space, and
     * a plain tap still dismisses — a drag is a scroll, not a tap, so panning never closes the view.
     */
    private fun attachZoom(iv: ImageView, onTap: () -> Unit) {
        var scale = 1f

        // Half the slack between the zoomed picture and the viewport: how far panning may travel.
        fun slack(): Pair<Float, Float> {
            val d = iv.drawable ?: return 0f to 0f
            val vw = iv.width.toFloat(); val vh = iv.height.toFloat()
            if (vw <= 0f || vh <= 0f || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return 0f to 0f
            // What FIT_CENTER actually drew, before our scaling.
            val fit = minOf(vw / d.intrinsicWidth, vh / d.intrinsicHeight)
            val w = d.intrinsicWidth * fit * scale
            val h = d.intrinsicHeight * fit * scale
            return ((w - vw) / 2f).coerceAtLeast(0f) to ((h - vh) / 2f).coerceAtLeast(0f)
        }

        fun clamp() {
            val (mx, my) = slack()
            iv.translationX = iv.translationX.coerceIn(-mx, mx)
            iv.translationY = iv.translationY.coerceIn(-my, my)
        }

        val scaler = ScaleGestureDetector(iv.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                scale = (scale * d.scaleFactor).coerceIn(1f, MAX_ZOOM)
                iv.scaleX = scale; iv.scaleY = scale
                if (scale == 1f) { iv.translationX = 0f; iv.translationY = 0f } else clamp()
                return true
            }
        })
        val tapper = GestureDetector(iv.context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { onTap(); return true }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scale <= 1f) return false
                iv.translationX -= dx; iv.translationY -= dy; clamp(); return true
            }
        })

        iv.isClickable = true
        iv.setOnTouchListener { _, e ->
            scaler.onTouchEvent(e)
            // Two-finger travel is a pinch, not a drag: don't let it pan as well.
            if (!scaler.isInProgress) tapper.onTouchEvent(e)
            true
        }
    }

    /** Longest-edge-bounded decode; null if the file isn't a readable image. */
    private fun decodeSampled(path: String, maxPx: Int): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var s = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / s > maxPx) s *= 2
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })
        }.getOrNull()
    }

    /**
     * Copies the original file into the device gallery under `Pictures/ClawPTT`.
     *
     * MediaStore on API 29+ needs no storage permission for the app's own inserts, which is the
     * whole reason this writes through the content resolver rather than to a path. `IS_PENDING`
     * keeps the half-written file hidden from gallery apps until the bytes are all there.
     */
    private fun saveToGallery(ctx: Context, path: String): Boolean = runCatching {
        val src = java.io.File(path)
        if (!src.exists()) return false
        val ext = src.extension.lowercase().ifBlank { "jpg" }
        val mime = when (ext) {
            "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"; else -> "image/jpeg"
        }
        val name = "clawptt_${System.currentTimeMillis()}.$ext"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ClawPTT")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        resolver.openOutputStream(uri).use { out ->
            if (out == null) { resolver.delete(uri, null, null); return false }
            src.inputStream().use { it.copyTo(out) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
        }
        android.util.Log.i("ClawPTT", "saved to gallery: $name (${src.length()}B)")
        true
    }.getOrElse {
        android.util.Log.w("ClawPTT", "save to gallery failed: ${it.message}")
        false
    }

    private fun titleView(ctx: Context, text: String) = TextView(ctx).apply {
        this.text = text; typeface = Ui.figtreeBold(ctx); sp(17f)
        setTextColor(C(ctx, R.color.oc_accent_pale)); setPadding(dp(ctx, 4f), 0, 0, dp(ctx, 8f))
    }

    private fun rowView(ctx: Context, item: Item, dialog: Dialog) = TextView(ctx).apply {
        text = item.label; typeface = Ui.figtree(ctx); sp(14f)
        setTextColor(C(ctx, if (item.marked) R.color.oc_accent_light else R.color.oc_text))
        setPadding(dp(ctx, 6f), dp(ctx, 14f), dp(ctx, 6f), dp(ctx, 14f))
        isClickable = true
        setOnClickListener { dialog.dismiss(); item.onTap() }
        item.onLong?.let { lo -> setOnLongClickListener { dialog.dismiss(); lo(); true } }
    }

    private fun divider(ctx: Context) = View(ctx).apply {
        setBackgroundColor(C(ctx, R.color.oc_divider_dim))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
    }

    private fun pillBtn(ctx: Context, text: String, fill: Int, textColor: Int, stroke: Int, onClick: () -> Unit) =
        TextView(ctx).apply {
            this.text = text; gravity = Gravity.CENTER; typeface = Ui.figtreeSemibold(ctx); sp(12.5f)
            setTextColor(C(ctx, textColor))
            background = if (stroke != 0) Ui.pillStroke(ctx, C(ctx, stroke)) else Ui.pill(C(ctx, fill))
            setPadding(dp(ctx, 22f), dp(ctx, 11f), dp(ctx, 22f), dp(ctx, 11f))
            isClickable = true; setOnClickListener { onClick() }
        }

    private fun buttonRow(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, dp(ctx, 14f), 0, 0)
    }

    private fun gap(ctx: Context) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(dp(ctx, 10f), 1) }

    /** A titled (optional) list of tappable items; per-item long-press supported. */
    fun menu(ctx: Context, title: String?, items: List<Item>, closeLabel: String? = "Close") {
        val (dlg, col) = shell(ctx)
        title?.let { col.addView(titleView(ctx, it)) }
        val listCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { i, it ->
            if (i > 0) listCol.addView(divider(ctx))
            listCol.addView(rowView(ctx, it, dlg))
        }
        val h = if (items.size > 6) dp(ctx, 320f) else WRAP_CONTENT
        col.addView(ScrollView(ctx).apply { addView(listCol) }, LinearLayout.LayoutParams(MATCH_PARENT, h))
        if (closeLabel != null) col.addView(buttonRow(ctx).apply {
            addView(pillBtn(ctx, closeLabel, 0, R.color.oc_text_secondary, R.color.oc_stroke) { dlg.dismiss() })
        })
        dlg.show()
    }

    /** Title + message + Cancel / accent confirm. */
    fun confirm(ctx: Context, title: String, message: String, confirmLabel: String, onConfirm: () -> Unit) {
        val (dlg, col) = shell(ctx)
        col.addView(titleView(ctx, title))
        col.addView(TextView(ctx).apply {
            text = message; typeface = Ui.figtree(ctx); sp(12.5f)
            setTextColor(C(ctx, R.color.oc_text_secondary)); setLineSpacing(0f, 1.35f)
            setPadding(dp(ctx, 4f), 0, dp(ctx, 4f), 0)
        })
        col.addView(buttonRow(ctx).apply {
            addView(pillBtn(ctx, "Cancel", 0, R.color.oc_text_secondary, R.color.oc_stroke) { dlg.dismiss() })
            addView(gap(ctx))
            addView(pillBtn(ctx, confirmLabel, R.color.oc_accent, R.color.oc_on_accent, 0) { dlg.dismiss(); onConfirm() })
        })
        dlg.show()
    }

    /** Title + text field + Cancel / Save. */
    fun input(ctx: Context, title: String, current: String, password: Boolean, multiline: Boolean = false, onSave: (String) -> Unit) {
        val (dlg, col) = shell(ctx)
        col.addView(titleView(ctx, title))
        val field = EditText(ctx).apply {
            setText(current); typeface = Ui.figtree(ctx); sp(13.5f)
            setTextColor(C(ctx, R.color.oc_text)); setHintTextColor(C(ctx, R.color.oc_text_tertiary))
            background = Ui.card(ctx, C(ctx, R.color.oc_bg), 10f).apply { setStroke(dp(ctx, 1.5f), C(ctx, R.color.oc_stroke)) }
            setPadding(dp(ctx, 14f), dp(ctx, 12f), dp(ctx, 14f), dp(ctx, 12f))
            inputType = when {
                password  -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                else      -> InputType.TYPE_CLASS_TEXT
            }
            if (multiline) { gravity = Gravity.TOP or Gravity.START; minLines = 5; maxLines = 12; isVerticalScrollBarEnabled = true }
            setSelection(current.length)
        }
        col.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(ctx, 6f) })
        col.addView(buttonRow(ctx).apply {
            addView(pillBtn(ctx, "Cancel", 0, R.color.oc_text_secondary, R.color.oc_stroke) { dlg.dismiss() })
            addView(gap(ctx))
            addView(pillBtn(ctx, "Save", R.color.oc_accent, R.color.oc_on_accent, 0) { dlg.dismiss(); onSave(field.text.toString()) })
        })
        dlg.show()
    }
}
