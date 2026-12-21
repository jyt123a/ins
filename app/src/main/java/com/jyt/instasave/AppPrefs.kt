package com.jyt.instasave

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SharedPreferences 기반 저장소.
 * 금액은 정밀도 손실이 없도록 "1000분의 1원(milli-won)" 단위 Long으로 저장한다.
 */
object AppPrefs {
    private const val PREFS_NAME = "insta_save_prefs"

    const val KEY_MINUTES = "minutes"
    const val KEY_PRICE = "price"
    const val KEY_UNSETTLED_MILLI = "unsettled_milli"
    const val KEY_SETTLED_TOTAL = "settled_total"
    const val KEY_TODAY_DATE = "today_date"
    const val KEY_TODAY_SECONDS = "today_seconds"
    const val KEY_TODAY_MILLI = "today_milli"
    const val KEY_TOTAL_SECONDS = "total_seconds"
    const val KEY_MONITORING = "monitoring"
    const val KEY_HISTORY = "history_json"

    /** 저금통 잔액(원 단위, 넣기/꺼내기로 늘고 줄어든다) */
    const val KEY_PIGGY_BALANCE = "piggy_balance_won"

    /** 지금까지 저금통에서 꺼낸 총액(원 단위) */
    const val KEY_TOTAL_WITHDRAWN = "total_withdrawn_won"

    /** 토스 송금용 저장 계좌 */
    const val KEY_ACCOUNT_BANK = "account_bank"
    const val KEY_ACCOUNT_NUMBER = "account_number"

    fun get(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun minutes(p: SharedPreferences): Int = p.getInt(KEY_MINUTES, 1).coerceAtLeast(1)

    fun price(p: SharedPreferences): Int = p.getInt(KEY_PRICE, 100).coerceAtLeast(0)

    /** 저금통 잔액(원) */
    fun piggyBalance(p: SharedPreferences): Long = p.getLong(KEY_PIGGY_BALANCE, 0L).coerceAtLeast(0L)

    /** 지금까지 저금통에 넣은 총액(원) — 미정산에서 옮긴 금액 + 직접 넣은 금액 */
    fun totalDeposited(p: SharedPreferences): Long = p.getLong(KEY_SETTLED_TOTAL, 0L).coerceAtLeast(0L)

    /** 지금까지 저금통에서 꺼낸 총액(원) */
    fun totalWithdrawn(p: SharedPreferences): Long = p.getLong(KEY_TOTAL_WITHDRAWN, 0L).coerceAtLeast(0L)

    fun accountBank(p: SharedPreferences): String = p.getString(KEY_ACCOUNT_BANK, "") ?: ""

    fun accountNumber(p: SharedPreferences): String = p.getString(KEY_ACCOUNT_NUMBER, "") ?: ""

    /**
     * 1초당 적립 금액(1000분의 1원 단위).
     * 예: 1분마다 100원 -> 100 * 1000 / 60 = 1666 (초당 약 1.666원)
     */
    fun milliWonPerSecond(p: SharedPreferences): Long {
        val denom = minutes(p).toLong() * 60L
        return price(p).toLong() * 1000L / denom
    }

    /** 1000분의 1원 -> 원 (반올림) */
    fun milliToWon(milli: Long): Long = (milli + 500L) / 1000L

    fun formatWon(won: Long): String = String.format(Locale.KOREA, "%,d원", won)

    fun formatWonSymbol(won: Long): String = "₩" + String.format(Locale.KOREA, "%,d", won)

    fun formatDuration(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return when {
            h > 0 -> "${h}시간 ${m}분"
            m > 0 -> "${m}분 ${s}초"
            else -> "${s}초"
        }
    }

    /** 플로팅 팝업용 MM:SS (1시간 넘으면 H:MM:SS) */
    fun formatClock(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) {
            String.format(Locale.KOREA, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.KOREA, "%02d:%02d", m, s)
        }
    }

    fun dateKey(ts: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date(ts))

    /** 날짜가 바뀌었으면 "오늘" 통계를 0으로 초기화한다. */
    fun ensureToday(p: SharedPreferences) {
        val today = dateKey(System.currentTimeMillis())
        val saved = p.getString(KEY_TODAY_DATE, "") ?: ""
        if (saved != today) {
            p.edit()
                .putString(KEY_TODAY_DATE, today)
                .putLong(KEY_TODAY_SECONDS, 0L)
                .putLong(KEY_TODAY_MILLI, 0L)
                .apply()
        }
    }

    /** 최신 기록을 맨 앞에 넣고 최대 100개 유지 */
    fun addHistory(p: SharedPreferences, entry: JSONObject) {
        val old = try {
            JSONArray(p.getString(KEY_HISTORY, "[]") ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
        val out = JSONArray()
        out.put(entry)
        val limit = minOf(old.length(), 99)
        for (i in 0 until limit) out.put(old.get(i))
        p.edit().putString(KEY_HISTORY, out.toString()).apply()
    }

    fun getHistory(p: SharedPreferences): List<JSONObject> {
        val arr = try {
            JSONArray(p.getString(KEY_HISTORY, "[]") ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
        val list = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { list.add(it) }
        }
        return list
    }
}
