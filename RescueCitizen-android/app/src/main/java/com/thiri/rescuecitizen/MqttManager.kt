package com.thiri.rescuecitizen

import android.content.Context
import info.mqtt.android.service.MqttAndroidClient
import org.eclipse.paho.client.mqttv3.*
import java.util.concurrent.ConcurrentHashMap

class MqttManager(
    context: Context,
    clientId: String
) {
    private val serverUri = "tcp://broker.hivemq.com:1883"
    private val client = MqttAndroidClient(context, serverUri, clientId)

    // topic -> handler
    private val topicHandlers = ConcurrentHashMap<String, (String) -> Unit>()

    // topic -> qos (so we can resubscribe on reconnect)
    private val subscriptions = ConcurrentHashMap<String, Int>()

    // ✅ track connection state (so Activity can prevent crashing publish/subscribe)
    @Volatile private var connected: Boolean = false

    fun isConnected(): Boolean = connected && client.isConnected

    fun connect(
        onConnected: () -> Unit,
        onError: (String) -> Unit
    ) {
        val options = MqttConnectOptions().apply {
            isAutomaticReconnect = true
            isCleanSession = false   // ✅ keep session + subscriptions
            connectionTimeout = 10
            keepAliveInterval = 30
        }

        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                connected = true
                if (reconnect) resubscribeAll()
                onConnected()
            }

            override fun connectionLost(cause: Throwable?) {
                connected = false
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {
                val t = topic ?: return
                val payload = message?.toString() ?: return
                topicHandlers[t]?.invoke(payload)
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })

        client.connect(options, null, object : IMqttActionListener {
            override fun onSuccess(asyncActionToken: IMqttToken?) {
                connected = true
                onConnected()
            }

            override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                connected = false
                onError(exception?.message ?: "MQTT connect failed")
            }
        })
    }

    fun subscribe(
        topic: String,
        qos: Int = 1,
        onMessage: (String) -> Unit,
        onSubscribed: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        topicHandlers[topic] = onMessage
        subscriptions[topic] = qos

        if (!isConnected()) {
            onError?.invoke("Not connected (subscribe skipped): $topic")
            return
        }

        client.subscribe(topic, qos, null, object : IMqttActionListener {
            override fun onSuccess(asyncActionToken: IMqttToken?) {
                onSubscribed?.invoke()
            }

            override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                onError?.invoke(exception?.message ?: "Subscribe failed: $topic")
            }
        })
    }

    private fun resubscribeAll() {
        if (!isConnected()) return
        for ((topic, qos) in subscriptions.entries) {
            try {
                client.subscribe(topic, qos)
            } catch (_: Exception) {}
        }
    }

    fun publish(
        topic: String,
        payload: String,
        qos: Int = 1,
        retained: Boolean = false,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        if (!isConnected()) {
            onError?.invoke("Not connected (publish skipped): $topic")
            return
        }

        val msg = MqttMessage(payload.toByteArray()).apply {
            this.qos = qos
            isRetained = retained
        }

        client.publish(topic, msg, null, object : IMqttActionListener {
            override fun onSuccess(asyncActionToken: IMqttToken?) {
                onSuccess?.invoke()
            }

            override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                onError?.invoke(exception?.message ?: "Publish failed: $topic")
            }
        })
    }

    // ✅ allow Activity to cleanly close
    fun disconnect() {
        try {
            if (client.isConnected) client.disconnect()
        } catch (_: Exception) {
        } finally {
            connected = false
        }
        try { client.unregisterResources() } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }
}