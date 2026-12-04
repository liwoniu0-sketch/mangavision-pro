package com.mangavision.pro.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.mangavision.pro.R
import com.mangavision.pro.batch.BatchState
import com.mangavision.pro.databinding.ItemTaskBinding

/**
 * 任务列表适配器。
 *
 * 用 DiffUtil 做最小刷新，避免批量处理时整列表闪烁。
 */
class TaskAdapter : RecyclerView.Adapter<TaskAdapter.VH>() {

    private var items: List<BatchState.ItemStatus> = emptyList()

    fun submit(newItems: List<BatchState.ItemStatus>) {
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = items.size
            override fun getNewListSize() = newItems.size
            override fun areItemsTheSame(o: Int, n: Int) =
                items[o].relativePath == newItems[n].relativePath
            override fun areContentsTheSame(o: Int, n: Int) =
                items[o].state == newItems[n].state &&
                    items[o].message == newItems[n].message
        })
        items = newItems
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTaskBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(b)
    }

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position], position)
    }

    class VH(private val b: ItemTaskBinding) : RecyclerView.ViewHolder(b.root) {

        fun bind(item: BatchState.ItemStatus, index: Int) {
            val ctx = b.root.context
            b.textIndex.text = "${index + 1}"

            // 文件名与相对路径分开显示，层级一目了然
            b.textName.text = item.name
            val dir = item.relativePath.substringBeforeLast('/', "")
            if (dir.isEmpty()) {
                b.textPath.visibility = android.view.View.GONE
            } else {
                b.textPath.visibility = android.view.View.VISIBLE
                b.textPath.text = "📁 $dir"
            }

            val stateColor: String
            val stateText: String
            val dotRes: Int
            when (item.state) {
                BatchState.ItemStatus.State.PENDING -> {
                    dotRes = R.color.dot_pending; stateText = "待处理"; stateColor = "#AAAAAA"
                }
                BatchState.ItemStatus.State.RUNNING -> {
                    dotRes = R.color.brand_primary; stateText = "处理中"; stateColor = "#FF6B35"
                }
                BatchState.ItemStatus.State.SUCCESS -> {
                    dotRes = R.color.dot_success; stateText = "完成"; stateColor = "#4CAF50"
                }
                BatchState.ItemStatus.State.FAILED -> {
                    dotRes = R.color.dot_failed; stateText = "失败"; stateColor = "#D9534F"
                }
                BatchState.ItemStatus.State.SKIPPED -> {
                    dotRes = R.color.dot_pending; stateText = "跳过"; stateColor = "#999999"
                }
            }

            // 圆点着色（保留 oval 形状）
            b.dotState.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(ctx, dotRes))
            }

            // 失败时显示原因；成功时显示诊断统计（识别/块/译/画）
            b.textState.text = when {
                item.message.isNotBlank() &&
                    (item.state == BatchState.ItemStatus.State.FAILED ||
                        item.state == BatchState.ItemStatus.State.SUCCESS) -> item.message
                else -> stateText
            }
            b.textState.setTextColor(android.graphics.Color.parseColor(stateColor))

            // 当前处理行加底色高亮
            b.root.setBackgroundColor(
                if (item.state == BatchState.ItemStatus.State.RUNNING)
                    android.graphics.Color.parseColor("#FFF3ED")
                else android.graphics.Color.WHITE
            )
        }
    }
}
