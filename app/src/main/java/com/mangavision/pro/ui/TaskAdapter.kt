package com.mangavision.pro.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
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
 * v4.0.0：
 * - 新增失败项「重试」按钮
 * - 诊断信息独立一行，超长可省略
 * - 当前处理行高亮
 */
class TaskAdapter(
    private val onRetry: (Int) -> Unit
) : RecyclerView.Adapter<TaskAdapter.VH>() {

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
        holder.bind(items[position], position, onRetry)
    }

    class VH(private val b: ItemTaskBinding) : RecyclerView.ViewHolder(b.root) {

        fun bind(item: BatchState.ItemStatus, index: Int, onRetry: (Int) -> Unit) {
            val ctx = b.root.context
            b.textIndex.text = "${index + 1}"
            b.textName.text = item.name

            // 子目录
            val dir = item.relativePath.substringBeforeLast('/', "")
            if (dir.isEmpty()) {
                b.textPath.visibility = View.GONE
            } else {
                b.textPath.visibility = View.VISIBLE
                b.textPath.text = "📁 $dir"
            }

            // 状态着色
            val stateColor: Int
            val stateText: String
            val dotRes: Int
            when (item.state) {
                BatchState.ItemStatus.State.PENDING -> {
                    dotRes = R.color.dot_pending
                    stateText = ctx.getString(R.string.state_pending)
                    stateColor = ContextCompat.getColor(ctx, R.color.text_hint)
                }
                BatchState.ItemStatus.State.RUNNING -> {
                    dotRes = R.color.brand_primary
                    stateText = ctx.getString(R.string.state_running)
                    stateColor = ContextCompat.getColor(ctx, R.color.brand_primary)
                }
                BatchState.ItemStatus.State.SUCCESS -> {
                    dotRes = R.color.dot_success
                    stateText = ctx.getString(R.string.state_success)
                    stateColor = ContextCompat.getColor(ctx, R.color.success)
                }
                BatchState.ItemStatus.State.FAILED -> {
                    dotRes = R.color.dot_failed
                    stateText = ctx.getString(R.string.state_failed)
                    stateColor = ContextCompat.getColor(ctx, R.color.danger)
                }
                BatchState.ItemStatus.State.SKIPPED -> {
                    dotRes = R.color.dot_pending
                    stateText = ctx.getString(R.string.state_skipped)
                    stateColor = ContextCompat.getColor(ctx, R.color.text_hint)
                }
            }

            b.dotState.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(ctx, dotRes))
            }

            b.textState.text = stateText
            b.textState.setTextColor(stateColor)

            // 诊断信息：成功/失败都显示
            if (item.message.isNotBlank()) {
                b.textDiag.visibility = View.VISIBLE
                b.textDiag.text = if (item.state == BatchState.ItemStatus.State.FAILED) {
                    "⚠ ${item.message}"
                } else {
                    item.message
                }
                b.textDiag.setTextColor(
                    if (item.state == BatchState.ItemStatus.State.FAILED)
                        ContextCompat.getColor(ctx, R.color.danger)
                    else ContextCompat.getColor(ctx, R.color.text_hint)
                )
            } else {
                b.textDiag.visibility = View.GONE
            }

            // 重试按钮：仅失败项显示
            val canRetry = item.state == BatchState.ItemStatus.State.FAILED &&
                BatchState.phase != BatchState.Phase.RUNNING
            b.btnRetry.visibility = if (canRetry) View.VISIBLE else View.GONE
            if (canRetry) {
                b.btnRetry.setOnClickListener { onRetry(index) }
            } else {
                b.btnRetry.setOnClickListener(null)
            }

            // 当前处理行轻高亮
            b.root.setCardBackgroundColor(
                if (item.state == BatchState.ItemStatus.State.RUNNING)
                    ContextCompat.getColor(ctx, R.color.brand_primary_light)
                else ContextCompat.getColor(ctx, R.color.bg_card)
            )
        }
    }
}
