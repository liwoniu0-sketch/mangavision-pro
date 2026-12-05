package com.mangavision.pro.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.mangavision.pro.databinding.DialogPickerBinding
import com.mangavision.pro.databinding.ItemPickerBinding

/**
 * 通用底部选择器。
 *
 * 替换系统原生 `AlertDialog.setItems` —— 那个弹窗是白底纯文字列表，
 * 和自定义 UI 风格完全脱节，用户反馈"啥玩意"。
 *
 * 这里提供：圆角底部弹层、图标、名称+描述两行、选中勾、点击涟漪。
 */
object PickerSheet {

    data class Item(
        val id: String,
        val name: String,
        val desc: String = "",
        val icon: String = "•"
    )

    fun show(
        context: Context,
        title: String,
        subtitle: String? = null,
        items: List<Item>,
        selectedId: String? = null,
        onPick: (Item) -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val b = DialogPickerBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(b.root)

        // 让 BottomSheet 自身背景透明，显示出我们自定义的圆角背景
        dialog.setOnShowListener {
            val sheet = dialog.findViewById<View>(
                com.google.android.material.R.id.design_bottom_sheet
            )
            sheet?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }

        b.textPickerTitle.text = title
        if (subtitle.isNullOrBlank()) {
            b.textPickerSubtitle.visibility = View.GONE
        } else {
            b.textPickerSubtitle.visibility = View.VISIBLE
            b.textPickerSubtitle.text = subtitle
        }

        b.btnPickerClose.setOnClickListener { dialog.dismiss() }

        b.recyclerPicker.layoutManager = LinearLayoutManager(context)
        b.recyclerPicker.adapter = Adapter(items, selectedId) { item ->
            dialog.dismiss()
            onPick(item)
        }

        dialog.show()
    }

    private class Adapter(
        private val items: List<Item>,
        private val selectedId: String?,
        private val onClick: (Item) -> Unit
    ) : RecyclerView.Adapter<Adapter.VH>() {

        class VH(val b: ItemPickerBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.b.textPickerIcon.text = item.icon
            holder.b.textPickerName.text = item.name
            if (item.desc.isBlank()) {
                holder.b.textPickerDesc.visibility = View.GONE
            } else {
                holder.b.textPickerDesc.visibility = View.VISIBLE
                holder.b.textPickerDesc.text = item.desc
            }
            holder.b.textPickerCheck.visibility =
                if (item.id == selectedId) View.VISIBLE else View.GONE
            holder.b.root.setOnClickListener { onClick(item) }
        }
    }
}
