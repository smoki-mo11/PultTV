package tv.pult.remote.ui

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import tv.pult.remote.data.AppInfo
import tv.pult.remote.databinding.ItemAppBinding

class AppAdapter(private val onClick: (AppInfo) -> Unit) : RecyclerView.Adapter<AppAdapter.Holder>() {

    private var all: List<AppInfo> = emptyList()
    private var visible: List<AppInfo> = emptyList()
    private val icons = HashMap<String, Bitmap>()

    private val palette = intArrayOf(
        0xFF4F8CFF.toInt(),
        0xFF8A5CFF.toInt(),
        0xFF35D07F.toInt(),
        0xFFFF8A4C.toInt(),
        0xFFFF5D73.toInt(),
        0xFF3FD0D4.toInt(),
    )

    fun submit(list: List<AppInfo>) {
        all = list
        visible = list
        notifyDataSetChanged()
    }

    /** Подставляет реальную иконку с ТВ; до её загрузки показывается буква-заглушка. */
    fun setIcon(pkg: String, icon: Bitmap) {
        icons[pkg] = icon
        val index = visible.indexOfFirst { it.pkg == pkg }
        if (index >= 0) notifyItemChanged(index)
    }

    fun filter(query: String) {
        val q = query.trim()
        visible = if (q.isEmpty()) {
            all
        } else {
            all.filter { it.name.contains(q, true) || it.pkg.contains(q, true) }
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(visible[position])
    }

    override fun getItemCount(): Int = visible.size

    inner class Holder(private val binding: ItemAppBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(app: AppInfo) {
            binding.appName.text = app.name
            val res = app.iconRes
            val icon = icons[app.pkg]
            if (res != null) {
                binding.appIcon.setImageResource(res)
                binding.appIcon.isVisible = true
                binding.appAvatar.isVisible = false
            } else if (icon != null) {
                binding.appIcon.setImageBitmap(icon)
                binding.appIcon.isVisible = true
                binding.appAvatar.isVisible = false
            } else {
                binding.appIcon.setImageDrawable(null)
                binding.appIcon.isVisible = false
                binding.appAvatar.isVisible = true
                binding.appAvatar.text = app.name.take(1).uppercase()
                val color = palette[(app.pkg.hashCode() and 0x7fffffff) % palette.size]
                binding.appAvatar.setTextColor(color)
            }
            binding.root.setOnClickListener { onClick(app) }
        }
    }
}
