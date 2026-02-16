package com.thiri.rescuecitizen

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SentHistoryActivity : ComponentActivity() {

    private lateinit var db: AppDatabase
    private lateinit var rv: RecyclerView
    private lateinit var tvSubtitle: TextView
    private lateinit var btnClear: Button

    private lateinit var myCaseId: String
    private val adapter = SentHistoryAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sent_history)

        db = AppDatabase.get(this)
        myCaseId = SosPrefs.getOrCreateCaseId(this)

        rv = findViewById(R.id.rvHistory)
        tvSubtitle = findViewById(R.id.tvSubtitle)
        btnClear = findViewById(R.id.btnClear)

        tvSubtitle.text = "My Sent Alert History (caseId: $myCaseId)"

        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        lifecycleScope.launch {
            db.sosSentDao().observeMine(myCaseId, limit = 200).collectLatest { list ->
                adapter.submit(list)
            }
        }

        btnClear.setOnClickListener {
            lifecycleScope.launch {
                db.sosSentDao().clearMine(myCaseId)
            }
        }
    }
}

private class SentHistoryAdapter : RecyclerView.Adapter<SentHistoryAdapter.VH>() {

    private val items = mutableListOf<SosSentEntity>()
    private val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    fun submit(list: List<SosSentEntity>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tv1: TextView = v.findViewById(android.R.id.text1)
        val tv2: TextView = v.findViewById(android.R.id.text2)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(android.R.layout.simple_list_item_2, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val x = items[position]
        holder.tv1.text = "${x.type} • ${sdf.format(Date(x.createdAt * 1000))}"
        holder.tv2.text = "(${x.lat}, ${x.lng})"
    }

    override fun getItemCount() = items.size
}
