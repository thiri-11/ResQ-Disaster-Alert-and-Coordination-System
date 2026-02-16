package com.thiri.rescuecitizen

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class RecentAlertsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recent_alerts)

        val db = AppDatabase.get(this)

        val rv = findViewById<RecyclerView>(R.id.rvAlerts)
        val adapter = AlertsAdapter()
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        lifecycleScope.launch {
            db.alertDao().observeRecent(50).collectLatest { list ->
                adapter.submit(list)
            }
        }
    }
}
