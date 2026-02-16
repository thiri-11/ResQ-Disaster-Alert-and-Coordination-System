package com.thiri.rescuecitizen

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecentAffectedAdapter(
    private val onClick: (AffectedPlaceEntity) -> Unit
) : RecyclerView.Adapter<RecentAffectedAdapter.VH>() {

    private val items = mutableListOf<AffectedPlaceEntity>()
    private val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    fun submit(list: List<AffectedPlaceEntity>) {
        items.clear()
        items.addAll(list.sortedByDescending { it.createdAt }.take(50))
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tvTop: TextView = v.findViewById(R.id.tvTop)
        val tvMsg: TextView = v.findViewById(R.id.tvMsg)
        val tvTime: TextView = v.findViewById(R.id.tvTime)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.row_alert, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val a = items[position]
        holder.tvTop.text = "${a.type} — Severity ${a.severity}"
        holder.tvMsg.text = a.title
        holder.tvTime.text = sdf.format(Date(a.createdAt * 1000))
        holder.itemView.setOnClickListener { onClick(a) }
    }

    override fun getItemCount() = items.size
}
