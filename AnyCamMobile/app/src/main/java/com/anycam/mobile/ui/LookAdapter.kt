package com.anycam.mobile.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.anycam.mobile.R
import com.anycam.mobile.color.LookPreset

class LookAdapter(
    val looks: MutableList<LookPreset>,
    private val onClick: (LookPreset) -> Unit,
) : RecyclerView.Adapter<LookAdapter.VH>() {

    /** Rendered preview thumbnails keyed by preset id. */
    private val thumbs = HashMap<String, Bitmap>()

    var selected = 0
        set(value) {
            val old = field
            field = value
            if (old in looks.indices) notifyItemChanged(old)
            if (value in looks.indices) notifyItemChanged(value)
        }

    class VH(item: View) : RecyclerView.ViewHolder(item) {
        val swatch: ImageView = item.findViewById(R.id.swatch)
        val name: TextView = item.findViewById(R.id.lookName)
        val category: TextView = item.findViewById(R.id.lookCategory)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_look, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = looks.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val look = looks[position]
        holder.name.text = look.name
        holder.category.text = look.category
        val thumb = thumbs[look.id]
        if (thumb != null) {
            holder.swatch.setImageBitmap(thumb)
        } else {
            holder.swatch.setImageDrawable(null)
            holder.swatch.setBackgroundColor(swatchColor(look))
        }
        holder.itemView.isSelected = position == selected
        holder.itemView.setOnClickListener { onClick(look) }
    }

    /** Sets (or replaces) the preview thumbnail for a preset and refreshes that item. */
    fun setThumb(presetId: String, bitmap: Bitmap) {
        thumbs[presetId] = bitmap
        val idx = looks.indexOfFirst { it.id == presetId }
        if (idx >= 0) notifyItemChanged(idx)
    }

    /** Clears all thumbnails (e.g. when a new photo is opened). */
    fun clearThumbs() {
        for (b in thumbs.values) if (!b.isRecycled) b.recycle()
        thumbs.clear()
        notifyDataSetChanged()
    }

    /** Moves an item for drag-and-drop reordering. */
    fun moveItem(from: Int, to: Int) {
        if (from !in looks.indices || to !in looks.indices) return
        val item = looks.removeAt(from)
        looks.add(to, item)
        notifyItemMoved(from, to)
        if (selected == from) selected = to
        else if (from < selected && to >= selected) selected--
        else if (from > selected && to <= selected) selected++
    }

    /** Replaces the selection by preset id. */
    fun selectById(id: String) {
        val idx = looks.indexOfFirst { it.id == id }
        if (idx >= 0) selected = idx
    }

    companion object {
        /** Fallback swatch color derived from the look's WB + saturation. */
        fun swatchColor(look: LookPreset): Int {
            val warm = look.temperature.coerceIn(-1f, 1f)
            val sat = (look.saturation.coerceIn(0f, 2f) / 2f)
            val t = (warm + 1f) / 2f
            val r = (70 + (220 - 70) * t).toInt()
            val g = (160 + (150 - 160) * t).toInt()
            val b = (200 + (80 - 200) * t).toInt()
            val gray = (r + g + b) / 3
            val rr = (gray + (r - gray) * (0.3f + sat * 0.9f)).toInt().coerceIn(0, 255)
            val gg = (gray + (g - gray) * (0.3f + sat * 0.9f)).toInt().coerceIn(0, 255)
            val bb = (gray + (b - gray) * (0.3f + sat * 0.9f)).toInt().coerceIn(0, 255)
            return if (look.saturation <= 0.01f) Color.rgb(90, 90, 90) else Color.rgb(rr, gg, bb)
        }
    }
}

/** Larger-preview grid shown in the swipe-up sheet; supports drag reorder. */
class SheetLookAdapter(
    val looks: MutableList<LookPreset>,
    private val thumbCache: Map<String, Bitmap>,
    private val cellRegistry: MutableMap<String, ImageView>,
    private val cellHeight: Int,
    private val isSelected: (LookPreset) -> Boolean,
    private val onClick: (LookPreset) -> Unit,
) : RecyclerView.Adapter<SheetLookAdapter.VH>() {

    class VH(val cell: FrameLayout, val image: ImageView, val label: TextView) :
        RecyclerView.ViewHolder(cell)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val density = ctx.resources.displayMetrics.density
        val cellPad = (3 * density).toInt()
        val cell = FrameLayout(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, cellHeight,
            )
            setPadding(cellPad, cellPad, cellPad, cellPad)
        }
        val image = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF1C1C1C.toInt())
        }
        cell.addView(
            image,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val label = TextView(ctx).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 11f
            maxLines = 1
            setBackgroundColor(0x99000000.toInt())
            setPadding(
                (6 * density).toInt(), (2 * density).toInt(),
                (6 * density).toInt(), (2 * density).toInt(),
            )
        }
        cell.addView(
            label,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        return VH(cell, image, label)
    }

    override fun getItemCount(): Int = looks.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val look = looks[position]
        holder.label.text = look.name
        holder.image.setImageBitmap(thumbCache[look.id])
        cellRegistry[look.id] = holder.image
        holder.cell.background = if (isSelected(look)) {
            GradientDrawable().apply {
                val d = holder.cell.resources.displayMetrics.density
                setStroke((2 * d).toInt().coerceAtLeast(2), 0xFFFFFFFF.toInt())
            }
        } else {
            null
        }
        holder.cell.setOnClickListener { onClick(look) }
    }

    override fun onViewRecycled(holder: VH) {
        super.onViewRecycled(holder)
        // Drop registry entries pointing at a recycled image so a late
        // thumbnail never paints into the wrong cell.
        cellRegistry.entries.removeIf { it.value === holder.image }
    }

    fun moveItem(from: Int, to: Int) {
        if (from !in looks.indices || to !in looks.indices) return
        val item = looks.removeAt(from)
        looks.add(to, item)
        notifyItemMoved(from, to)
    }
}
