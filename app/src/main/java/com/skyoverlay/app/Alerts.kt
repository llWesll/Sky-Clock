package com.skyoverlay.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.util.Log
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Notificacoes com som:
 *  - Geyser e Vovo: 10 e 5 minutos antes de comecar
 *  - Fragmento: quando ele cai (comeca no portal)
 * Usam o AlarmManager, entao tocam mesmo com a tela apagada e com o relogio escondido.
 */
object Alerts {
    const val CH_EVENTS = "alert_events"
    const val CH_SHARDS = "alert_shards"
    val LEADS = listOf(10, 5)

    /** Um aviso agendado. leadMin = minutos antes (eventos); 0 para fragmento. */
    data class Item(
        val triggerMs: Long,
        val startMs: Long,
        val title: String,
        val leadMin: Int,
        val shard: ShardKind?,
        val place: String,
        val realm: String,
    ) {
        fun toIntent(i: Intent): Intent = i
            .putExtra("trigger", triggerMs).putExtra("start", startMs)
            .putExtra("title", title).putExtra("lead", leadMin)
            .putExtra("shard", shard?.name ?: "").putExtra("place", place).putExtra("realm", realm)

        companion object {
            fun fromIntent(i: Intent): Item? {
                if (!i.hasExtra("trigger")) return null
                return Item(
                    i.getLongExtra("trigger", 0L), i.getLongExtra("start", 0L),
                    i.getStringExtra("title") ?: "", i.getIntExtra("lead", 0),
                    i.getStringExtra("shard")?.takeIf { it.isNotEmpty() }?.let { ShardKind.valueOf(it) },
                    i.getStringExtra("place") ?: "", i.getStringExtra("realm") ?: ""
                )
            }
        }
    }

    /** Proximo aviso depois de afterMs (ou null se tudo estiver desligado). */
    fun next(afterMs: Long, prefs: android.content.SharedPreferences): Item? {
        val now = Instant.ofEpochMilli(afterMs).atZone(Events.SKY_ZONE)
        val out = mutableListOf<Item>()

        for (e in Events.list) {
            if (!Options.notifEvent(prefs, e.name)) continue
            val st = Events.state(e, now).start
            for (s in listOf(st, st.plusHours(2))) {
                val startMs = s.toInstant().toEpochMilli()
                for (lead in LEADS) {
                    if (!Options.notifLead(prefs, lead)) continue
                    val t = startMs - lead * 60_000L
                    if (t > afterMs) out += Item(t, startMs, e.name, lead, null, "", "")
                }
            }
        }

        if (Options.notifShards(prefs)) {
            val today = now.toLocalDate()
            for (i in 0L..3L) {
                val date = today.plusDays(i)
                val day = Shards.forDate(date) ?: continue
                val place = day.places[(date.dayOfMonth - 1) % Shards.REALMS.size]
                val realm = Shards.REALMS[(date.dayOfMonth - 1) % Shards.REALMS.size]
                for (s in Shards.starts(date)) {
                    val ms = s.toInstant().toEpochMilli()
                    if (ms > afterMs) out += Item(ms, ms, "Fragmento", 0, day.kind, place, realm)
                }
            }
        }
        return out.minByOrNull { it.triggerMs }
    }

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        fun channel(id: String, name: String, desc: String) = NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
            description = desc
            setSound(sound, attrs)
            enableVibration(true)
        }
        nm.createNotificationChannel(channel(CH_EVENTS, "Geyser e Vovó", "Aviso 10 e 5 minutos antes dos eventos"))
        nm.createNotificationChannel(channel(CH_SHARDS, "Fragmento", "Aviso quando o fragmento cai"))
    }

    /** Mostra a notificacao. force = ignora a checagem de "ja passou" (usado no teste). */
    fun post(ctx: Context, item: Item, force: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        val isShard = item.shard != null
        val endMs = if (isShard) item.startMs + Shards.LAND_SEC * 1000L else item.startMs
        if (!force && nowMs >= endMs) return   // chegou tarde demais (celular dormindo): nao avisa

        ensureChannels(ctx)
        val local = ZoneId.systemDefault()
        val hm = DateTimeFormatter.ofPattern("HH:mm")
        fun at(ms: Long) = hm.format(Instant.ofEpochMilli(ms).atZone(local))

        val title: String
        val text: String
        if (isShard) {
            title = "Fragmento ${item.shard!!.label.lowercase()} caiu!"
            text = "${item.place} (${item.realm}). Pousa às ${at(endMs)}."
        } else {
            val min = maxOf(1L, (item.startMs - nowMs + 59_999L) / 60_000L)
            title = "${item.title} em $min min"
            text = "Começa às ${at(item.startMs)}."
        }

        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(ctx, if (isShard) CH_SHARDS else CH_EVENTS)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_EVENT)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setWhen(endMs)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(maxOf(60_000L, endMs - nowMs))
        if (isShard) b.setColor(if (item.shard == ShardKind.RED) Palette.SHARD_RED else Palette.SHARD_BLACK)

        val id = (item.triggerMs / 1000L).toInt()
        ctx.getSystemService(NotificationManager::class.java).notify(id, b.build())
    }

    /** Dispara um exemplo de cada tipo, para testar o som. */
    fun test(ctx: Context) {
        val now = System.currentTimeMillis()
        if (BuildConfig.HAS_EVENTS) post(ctx, Item(now, now + 10 * 60_000L, "Geyser", 10, null, "", ""), true)
        if (BuildConfig.HAS_SHARDS) post(ctx, Item(now + 1, now, "Fragmento", 0, ShardKind.RED, "Ninho do Pássaro", "Campina"), true)
    }
}

object AlertScheduler {
    const val ACTION = "com.skyoverlay.app.ALERT"

    private fun pending(ctx: Context, item: Alerts.Item?): PendingIntent {
        val i = Intent(ctx, AlertReceiver::class.java).setAction(ACTION)
        item?.toIntent(i)
        return PendingIntent.getBroadcast(
            ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Agenda o proximo aviso (sempre existe so um alarme pendente). */
    fun schedule(ctx: Context, afterMs: Long = System.currentTimeMillis()) {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val am = ctx.getSystemService(AlarmManager::class.java)
        val item = Alerts.next(afterMs, prefs)
        if (item == null) {
            am.cancel(pending(ctx, null))
            return
        }
        val pi = pending(ctx, item)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerMs, pi)
        } catch (e: SecurityException) {
            Log.w("SkyOverlay", "sem alarme exato; usando alarme normal", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerMs, pi)
        }
    }
}

/** Recebe o alarme (mostra o aviso e agenda o proximo) e reagenda apos reiniciar o celular ou atualizar o app. */
class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        try {
            if (intent.action == AlertScheduler.ACTION) {
                val item = Alerts.Item.fromIntent(intent)
                if (item != null) Alerts.post(ctx, item)
                AlertScheduler.schedule(ctx, maxOf(System.currentTimeMillis(), item?.triggerMs ?: 0L))
            } else {
                AlertScheduler.schedule(ctx)
            }
        } catch (e: Exception) {
            Log.e("SkyOverlay", "falha no aviso", e)
        }
    }
}
