package com.jyt.instasave

import android.Manifest
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.jyt.instasave.databinding.ActivityMainBinding
import com.jyt.instasave.databinding.ItemHistoryBinding
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences

    private val handler = Handler(Looper.getMainLooper())
    private var lastHistoryHash = -1

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 1000L)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionViews()
        if (!granted) {
            Toast.makeText(this, "알림을 허용해야 감시 상태를 표시할 수 있어요", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = AppPrefs.get(this)

        // 저장된 설정값을 입력칸에 채운다 (화면 회전 시에는 시스템이 복원)
        if (savedInstanceState == null) {
            binding.etMinutes.setText(AppPrefs.minutes(prefs).toString())
            binding.etPrice.setText(AppPrefs.price(prefs).toString())
            binding.etBankName.setText(AppPrefs.accountBank(prefs))
            binding.etAccountNumber.setText(AppPrefs.accountNumber(prefs))
        }

        val rateWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateRatePreview()
            }
        }
        binding.etMinutes.addTextChangedListener(rateWatcher)
        binding.etPrice.addTextChangedListener(rateWatcher)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            binding.rowNotification.visibility = View.GONE
        }

        // 권한 버튼
        binding.btnUsagePermission.setOnClickListener { openUsageAccessSettings() }
        binding.btnOverlayPermission.setOnClickListener { openOverlaySettings() }
        binding.btnNotificationPermission.setOnClickListener { onNotificationButtonClicked() }

        // 정산(미정산 -> 저금통) · 저금통 넣기/꺼내기
        binding.btnSettle.setOnClickListener { settle() }
        binding.btnPiggyDeposit.setOnClickListener { depositToPiggy() }
        binding.btnPiggyWithdraw.setOnClickListener { withdrawFromPiggy() }

        // 계좌 저장 · 토스 송금
        binding.btnSaveAccount.setOnClickListener { saveAccount() }
        binding.btnTossTransfer.setOnClickListener { transferViaToss() }

        // 감시 시작 / 중지
        binding.btnToggleMonitor.setOnClickListener { toggleMonitoring() }

        // 설정 저장
        binding.btnSaveSettings.setOnClickListener { saveSettings() }
    }

    override fun onResume() {
        super.onResume()
        AppPrefs.ensureToday(prefs)
        updatePermissionViews()
        updateAccountViews()
        lastHistoryHash = -1
        refreshUi()
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    // ------------------------------------------------------------ UI 갱신

    private fun refreshUi() {
        AppPrefs.ensureToday(prefs)
        val todaySeconds = prefs.getLong(AppPrefs.KEY_TODAY_SECONDS, 0L)
        val todayMilli = prefs.getLong(AppPrefs.KEY_TODAY_MILLI, 0L)
        val unsettledMilli = prefs.getLong(AppPrefs.KEY_UNSETTLED_MILLI, 0L)
        val piggyBalance = AppPrefs.piggyBalance(prefs)
        val totalDeposited = AppPrefs.totalDeposited(prefs)
        val totalWithdrawn = AppPrefs.totalWithdrawn(prefs)
        val monitoring = prefs.getBoolean(AppPrefs.KEY_MONITORING, false)

        binding.tvTodayTime.text = AppPrefs.formatDuration(todaySeconds)
        binding.tvTodayAmount.text = AppPrefs.formatWon(AppPrefs.milliToWon(todayMilli))
        binding.tvUnsettled.text = AppPrefs.formatWon(AppPrefs.milliToWon(unsettledMilli))
        binding.tvPiggyBalance.text = AppPrefs.formatWon(piggyBalance)
        binding.tvPiggySummary.text = "누적 넣은 금액 " + AppPrefs.formatWon(totalDeposited) +
            " · 꺼낸 금액 " + AppPrefs.formatWon(totalWithdrawn)

        val canWithdraw = piggyBalance > 0L
        binding.btnPiggyWithdraw.isEnabled = canWithdraw
        binding.btnPiggyWithdraw.alpha = if (canWithdraw) 1f else 0.45f

        val canSettle = AppPrefs.milliToWon(unsettledMilli) > 0L
        binding.btnSettle.isEnabled = canSettle
        binding.btnSettle.alpha = if (canSettle) 1f else 0.45f

        if (monitoring) {
            binding.tvMonitorStatus.text = "● 감시 중"
            binding.tvMonitorStatus.setTextColor(ContextCompat.getColor(this, R.color.insta_pink))
            binding.btnToggleMonitor.text = "감시 중지"
        } else {
            binding.tvMonitorStatus.text = "○ 감시 중지됨"
            binding.tvMonitorStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.btnToggleMonitor.text = "감시 시작"
        }

        updateRatePreview()

        val historyHash = (prefs.getString(AppPrefs.KEY_HISTORY, "") ?: "").hashCode()
        if (historyHash != lastHistoryHash) {
            lastHistoryHash = historyHash
            renderHistory()
        }
    }

    private fun updateRatePreview() {
        val savedMinutes = AppPrefs.minutes(prefs)
        val savedPrice = AppPrefs.price(prefs)
        val minutes = binding.etMinutes.text?.toString()?.toIntOrNull()?.coerceAtLeast(1) ?: savedMinutes
        val price = binding.etPrice.text?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: savedPrice
        val perSecond = price.toDouble() / (minutes.toLong() * 60L)
        binding.tvRatePreview.text = String.format(
            Locale.KOREA,
            "계산 기준: %d분마다 %,d원 → 1초당 약 %.2f원씩 초 단위로 적립돼요",
            minutes, price, perSecond
        )
    }

    private fun renderHistory() {
        val entries = AppPrefs.getHistory(prefs)
        binding.llHistory.removeAllViews()
        if (entries.isEmpty()) {
            binding.tvHistoryEmpty.visibility = View.VISIBLE
            return
        }
        binding.tvHistoryEmpty.visibility = View.GONE
        val inflater = LayoutInflater.from(this)
        val dateFormat = SimpleDateFormat("M월 d일 a h:mm", Locale.KOREA)
        val pink = ContextCompat.getColor(this, R.color.insta_pink)
        val green = ContextCompat.getColor(this, R.color.success_green)
        val orange = ContextCompat.getColor(this, R.color.warning_orange)

        entries.take(30).forEach { entry: JSONObject ->
            val item = ItemHistoryBinding.inflate(inflater, binding.llHistory, false)
            val type = entry.optString("t")
            val ts = entry.optLong("ts", 0L)
            item.tvHistorySubtitle.text = dateFormat.format(Date(ts))
            if (type == "settle") {
                val won = entry.optLong("won", 0L)
                item.tvHistoryTitle.text = "🐷 저금통에 넣기 (미정산)"
                item.tvHistoryAmount.text = "+" + AppPrefs.formatWonSymbol(won)
                item.tvHistoryAmount.setTextColor(green)
            } else if (type == "deposit") {
                val won = entry.optLong("won", 0L)
                item.tvHistoryTitle.text = "➕ 저금통에 넣기"
                item.tvHistoryAmount.text = "+" + AppPrefs.formatWonSymbol(won)
                item.tvHistoryAmount.setTextColor(green)
            } else if (type == "withdraw") {
                val won = entry.optLong("won", 0L)
                item.tvHistoryTitle.text = "➖ 저금통에서 꺼내기"
                item.tvHistoryAmount.text = "-" + AppPrefs.formatWonSymbol(won)
                item.tvHistoryAmount.setTextColor(orange)
            } else {
                val sec = entry.optLong("sec", 0L)
                val milli = entry.optLong("milli", 0L)
                item.tvHistoryTitle.text = "📸 인스타 " + AppPrefs.formatDuration(sec)
                item.tvHistoryAmount.text = "+" + AppPrefs.formatWonSymbol(AppPrefs.milliToWon(milli))
                item.tvHistoryAmount.setTextColor(pink)
            }
            binding.llHistory.addView(item.root)
        }
    }

    // ------------------------------------------------------------ 권한

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    private fun hasNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun updatePermissionViews() {
        val okColor = ContextCompat.getColor(this, R.color.success_green)
        val needColor = ContextCompat.getColor(this, R.color.warning_orange)

        val usage = hasUsageAccess()
        binding.tvUsageStatus.text = if (usage) "허용됨" else "필요해요"
        binding.tvUsageStatus.setTextColor(if (usage) okColor else needColor)
        binding.btnUsagePermission.text = if (usage) "설정" else "허용하기"

        val overlay = hasOverlayPermission()
        binding.tvOverlayStatus.text = if (overlay) "허용됨" else "필요해요"
        binding.tvOverlayStatus.setTextColor(if (overlay) okColor else needColor)
        binding.btnOverlayPermission.text = if (overlay) "설정" else "허용하기"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val noti = hasNotificationPermission()
            binding.tvNotificationStatus.text = if (noti) "허용됨" else "필요해요"
            binding.tvNotificationStatus.setTextColor(if (noti) okColor else needColor)
            binding.btnNotificationPermission.text = if (noti) "설정" else "허용하기"
        }
    }

    private fun openUsageAccessSettings() {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: Exception) {
                Toast.makeText(this, "설정 화면을 열 수 없어요", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (e2: Exception) {
                Toast.makeText(this, "설정 화면을 열 수 없어요", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onNotificationButtonClicked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!hasNotificationPermission()) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            try {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "알림 설정을 열 수 없어요", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ------------------------------------------------------------ 동작

    private fun settle() {
        val unsettledMilli = prefs.getLong(AppPrefs.KEY_UNSETTLED_MILLI, 0L)
        val won = AppPrefs.milliToWon(unsettledMilli)
        if (won <= 0L) {
            Toast.makeText(this, "저금통에 넣을 미정산 금액이 없어요", Toast.LENGTH_SHORT).show()
            return
        }
        val newBalance = AppPrefs.piggyBalance(prefs) + won
        val newTotalDeposited = AppPrefs.totalDeposited(prefs) + won
        prefs.edit()
            .putLong(AppPrefs.KEY_UNSETTLED_MILLI, 0L)
            .putLong(AppPrefs.KEY_PIGGY_BALANCE, newBalance)
            .putLong(AppPrefs.KEY_SETTLED_TOTAL, newTotalDeposited)
            .apply()

        val entry = JSONObject()
            .put("t", "settle")
            .put("ts", System.currentTimeMillis())
            .put("won", won)
        AppPrefs.addHistory(prefs, entry)

        lastHistoryHash = -1
        refreshUi()
        Toast.makeText(
            this,
            "미정산 ${AppPrefs.formatWon(won)}을 저금통에 넣었어요 🐷 (잔액 ${AppPrefs.formatWon(newBalance)})",
            Toast.LENGTH_LONG
        ).show()
    }

    /** 입력한 금액(원)을 읽어온다. 1원 이상 정수가 아니면 null. */
    private fun readPiggyAmount(): Long? {
        val amount = binding.etPiggyAmount.text?.toString()?.trim()?.toLongOrNull()
        return if (amount != null && amount > 0L) amount else null
    }

    private fun depositToPiggy() {
        val amount = readPiggyAmount()
        if (amount == null) {
            Toast.makeText(this, "넣을 금액을 1원 이상 숫자로 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        val newBalance = AppPrefs.piggyBalance(prefs) + amount
        val newTotalDeposited = AppPrefs.totalDeposited(prefs) + amount
        prefs.edit()
            .putLong(AppPrefs.KEY_PIGGY_BALANCE, newBalance)
            .putLong(AppPrefs.KEY_SETTLED_TOTAL, newTotalDeposited)
            .apply()

        val entry = JSONObject()
            .put("t", "deposit")
            .put("ts", System.currentTimeMillis())
            .put("won", amount)
        AppPrefs.addHistory(prefs, entry)

        binding.etPiggyAmount.setText("")
        lastHistoryHash = -1
        refreshUi()
        Toast.makeText(
            this,
            "${AppPrefs.formatWon(amount)} 저금통에 넣었어요 🐷 (잔액 ${AppPrefs.formatWon(newBalance)})",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun withdrawFromPiggy() {
        val amount = readPiggyAmount()
        if (amount == null) {
            Toast.makeText(this, "꺼낼 금액을 1원 이상 숫자로 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        val balance = AppPrefs.piggyBalance(prefs)
        if (amount > balance) {
            Toast.makeText(
                this,
                "저금통 잔액(${AppPrefs.formatWon(balance)})보다 많이 꺼낼 수 없어요",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val newBalance = balance - amount
        prefs.edit()
            .putLong(AppPrefs.KEY_PIGGY_BALANCE, newBalance)
            .putLong(AppPrefs.KEY_TOTAL_WITHDRAWN, AppPrefs.totalWithdrawn(prefs) + amount)
            .apply()

        val entry = JSONObject()
            .put("t", "withdraw")
            .put("ts", System.currentTimeMillis())
            .put("won", amount)
        AppPrefs.addHistory(prefs, entry)

        binding.etPiggyAmount.setText("")
        lastHistoryHash = -1
        refreshUi()
        Toast.makeText(
            this,
            "${AppPrefs.formatWon(amount)} 저금통에서 꺼냈어요 (잔액 ${AppPrefs.formatWon(newBalance)})",
            Toast.LENGTH_SHORT
        ).show()
    }

    // ------------------------------------------------------------ 계좌 · 토스 송금

    private fun updateAccountViews() {
        val bank = AppPrefs.accountBank(prefs).trim()
        val number = AppPrefs.accountNumber(prefs).trim()
        binding.tvSavedAccount.text = if (number.isEmpty()) {
            "저장된 계좌: 없음"
        } else {
            "저장된 계좌: " + listOf(bank, number).filter { it.isNotEmpty() }.joinToString(" ")
        }
    }

    private fun saveAccount() {
        val bank = binding.etBankName.text?.toString()?.trim().orEmpty()
        val number = binding.etAccountNumber.text?.toString()?.trim().orEmpty()
        if (number.isEmpty()) {
            Toast.makeText(this, "계좌번호를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit()
            .putString(AppPrefs.KEY_ACCOUNT_BANK, bank)
            .putString(AppPrefs.KEY_ACCOUNT_NUMBER, number)
            .apply()
        updateAccountViews()
        Toast.makeText(this, "저금 계좌를 저장했어요", Toast.LENGTH_SHORT).show()
    }

    /**
     * 저장된 계좌번호(없으면 미정산 금액, 그것도 없으면 저금통 잔액)를 클립보드에 복사한 뒤 토스 앱을 연다.
     * 토스가 없어도 클립보드 복사는 그대로 유지되고 안내 토스트를 띄운다.
     */
    private fun transferViaToss() {
        val bank = AppPrefs.accountBank(prefs).trim()
        val number = AppPrefs.accountNumber(prefs).trim()

        val copyText: String
        val copyLabel: String
        if (number.isNotEmpty()) {
            copyText = number
            copyLabel = if (bank.isNotEmpty()) "$bank $number 계좌번호" else "$number 계좌번호"
        } else {
            val unsettledWon = AppPrefs.milliToWon(prefs.getLong(AppPrefs.KEY_UNSETTLED_MILLI, 0L))
            val amount = if (unsettledWon > 0L) unsettledWon else AppPrefs.piggyBalance(prefs)
            if (amount <= 0L) {
                Toast.makeText(
                    this,
                    "먼저 저금 계좌를 저장하거나 저금할 금액을 만들어 주세요",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            copyText = amount.toString()
            copyLabel = "보낼 금액 ${AppPrefs.formatWon(amount)}"
        }

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        try {
            clipboard?.setPrimaryClip(ClipData.newPlainText("토스 송금", copyText))
        } catch (e: Exception) {
            // 클립보드에 못 넣어도 토스 실행은 시도한다.
        }

        val launched = launchToss()
        val message = if (launched) {
            "$copyLabel 복사 완료! 토스 앱을 열었어요"
        } else {
            "$copyLabel 복사 완료! 토스 앱이 설치되어 있지 않아 클립보드에만 복사했어요"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /** viva.republica.toss 런처 인텐트 → 실패하면 supertoss:// URI 순으로 시도 */
    private fun launchToss(): Boolean {
        val tossPackage = "viva.republica.toss"
        val candidates = ArrayList<Intent>()
        try {
            packageManager.getLaunchIntentForPackage(tossPackage)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                candidates.add(launch)
            }
        } catch (e: Exception) {
            // 아래 supertoss:// 시도로 넘어간다
        }
        candidates.add(
            Intent(Intent.ACTION_VIEW, Uri.parse("supertoss://"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return true
            } catch (e: Exception) {
                // 다음 후보 시도
            }
        }
        return false
    }

    private fun saveSettings() {
        val minutes = binding.etMinutes.text?.toString()?.toIntOrNull()
        val price = binding.etPrice.text?.toString()?.toIntOrNull()
        if (minutes == null || minutes < 1) {
            Toast.makeText(this, "몇 분마다인지 1 이상의 숫자를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        if (price == null || price < 0) {
            Toast.makeText(this, "단가를 0 이상의 숫자로 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit()
            .putInt(AppPrefs.KEY_MINUTES, minutes)
            .putInt(AppPrefs.KEY_PRICE, price)
            .apply()
        updateRatePreview()
        Toast.makeText(
            this,
            "저장했어요: ${minutes}분마다 ${AppPrefs.formatWon(price.toLong())}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun toggleMonitoring() {
        val monitoring = prefs.getBoolean(AppPrefs.KEY_MONITORING, false)
        if (monitoring) {
            stopService(Intent(this, InstaMonitorService::class.java))
            prefs.edit().putBoolean(AppPrefs.KEY_MONITORING, false).apply()
            refreshUi()
            Toast.makeText(this, "감시를 중지했어요", Toast.LENGTH_SHORT).show()
            return
        }

        // 사용정보 접근 권한은 필수
        if (!hasUsageAccess()) {
            Toast.makeText(
                this, "먼저 '사용정보 접근' 권한을 허용해 주세요", Toast.LENGTH_LONG
            ).show()
            openUsageAccessSettings()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission()) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!hasOverlayPermission()) {
            Toast.makeText(
                this,
                "플로팅 팝업을 보려면 '다른 앱 위에 표시'도 허용해 주세요",
                Toast.LENGTH_LONG
            ).show()
        }

        val intent = Intent(this, InstaMonitorService::class.java)
            .setAction(InstaMonitorService.ACTION_START)
        try {
            ContextCompat.startForegroundService(this, intent)
            prefs.edit().putBoolean(AppPrefs.KEY_MONITORING, true).apply()
            Toast.makeText(
                this, "감시를 시작했어요. 인스타를 열면 자동으로 기록돼요", Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            prefs.edit().putBoolean(AppPrefs.KEY_MONITORING, false).apply()
            Toast.makeText(this, "감시를 시작하지 못했어요: ${e.message}", Toast.LENGTH_LONG).show()
        }
        refreshUi()
    }
}
