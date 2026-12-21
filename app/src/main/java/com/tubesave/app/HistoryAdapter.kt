package com.tubesave.app

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.tubesave.app.databinding.ItemHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryAdapter(
    private val onItemClick: (HistoryItem) -> Unit,
    private val onDeleteClick: (HistoryItem) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.Holder>() {

    private val items = mutableListOf<HistoryItem>()
    private val dateFormat = SimpleDateFormat("dd MMM, HH:mm", Locale("id", "ID"))

    fun submitList(newItems: List<HistoryItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemHistoryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.binding.tvHistoryTitle.text = item.title
        holder.binding.tvHistoryChannel.text = item.channel
        val dateText = dateFormat.format(Date(item.timestamp))
        holder.binding.tvHistoryMeta.text = "${item.qualityLabel} • ${item.folderLabel} • $dateText"
        holder.binding.ivHistoryThumb.load(item.thumbnailUrl) {
            crossfade(true)
        }
        holder.binding.root.setOnClickListener {
            onItemClick(item)
        }
        holder.binding.btnDeleteHistory.setOnClickListener {
            onDeleteClick(item)
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root)
}
