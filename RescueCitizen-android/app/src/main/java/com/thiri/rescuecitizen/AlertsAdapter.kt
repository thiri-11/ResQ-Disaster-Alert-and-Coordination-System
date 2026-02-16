package com.thiri.rescuecitizen

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AlertsAdapter : RecyclerView.Adapter<AlertsAdapter.VH>() {

    private val items = mutableListOf<AlertEntity>()
    private val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    fun submit(list: List<AlertEntity>) {
        items.clear()
        items.addAll(list)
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
        holder.tvTop.text = "${a.region} — ${a.severity}"
        holder.tvMsg.text = a.message
        holder.tvTime.text = sdf.format(Date(a.createdAt * 1000))
    }

    override fun getItemCount() = items.size
}
