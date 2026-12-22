package com.pocketmuse.agent.ui

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import com.pocketmuse.agent.R
import com.pocketmuse.agent.data.ChatMessage
import com.pocketmuse.agent.data.MessageSender
import com.pocketmuse.agent.databinding.ItemChatMessageBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatAdapter(
    private val onApprove: (String) -> Unit,
    private val onCancel: (String) -> Unit
) : RecyclerView.Adapter<ChatAdapter.Holder>() {

    private val items = mutableListOf<ChatMessage>()
    private val timeFormat = SimpleDateFormat("hh:mm a", Locale.getDefault())

    fun submitList(newItems: List<ChatMessage>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemChatMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val msg = items[position]
        val b = holder.binding

        val params = b.bubbleContainer.layoutParams as LinearLayout.LayoutParams
        when (msg.sender) {
            MessageSender.USER -> {
                b.rowRoot.gravity = Gravity.END
                b.bubbleContainer.setBackgroundResource(R.drawable.bg_bubble_user)
                params.gravity = Gravity.END
                b.tvBadge.visibility = View.GONE
                b.approvalButtons.visibility = View.GONE
            }
            MessageSender.APPROVAL -> {
                b.rowRoot.gravity = Gravity.START
                b.bubbleContainer.setBackgroundResource(R.drawable.bg_bubble_approval)
                params.gravity = Gravity.START
                b.tvBadge.visibility = View.VISIBLE
                b.tvBadge.text = "SAFETY APPROVAL • ${msg.sourceBadge}"
                b.approvalButtons.visibility = if (msg.approvalResolved) View.GONE else View.VISIBLE
                val id = msg.approvalId.orEmpty()
                b.btnApprove.setOnClickListener { onApprove(id) }
                b.btnCancel.setOnClickListener { onCancel(id) }
            }
            MessageSender.SYSTEM -> {
                b.rowRoot.gravity = Gravity.CENTER_HORIZONTAL
                b.bubbleContainer.setBackgroundResource(R.drawable.bg_bubble_agent)
                params.gravity = Gravity.CENTER_HORIZONTAL
                b.tvBadge.visibility = if (msg.sourceBadge.isNotBlank()) View.VISIBLE else View.GONE
                b.tvBadge.text = msg.sourceBadge
                b.approvalButtons.visibility = View.GONE
            }
            MessageSender.AGENT -> {
                b.rowRoot.gravity = Gravity.START
                b.bubbleContainer.setBackgroundResource(R.drawable.bg_bubble_agent)
                params.gravity = Gravity.START
                b.tvBadge.visibility = if (msg.sourceBadge.isNotBlank()) View.VISIBLE else View.GONE
                b.tvBadge.text = msg.sourceBadge
                b.approvalButtons.visibility = View.GONE
            }
        }
        b.bubbleContainer.layoutParams = params
        b.tvMessage.text = msg.text
        b.tvTime.text = timeFormat.format(Date(msg.timestamp))
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemChatMessageBinding) : RecyclerView.ViewHolder(binding.root)
}
