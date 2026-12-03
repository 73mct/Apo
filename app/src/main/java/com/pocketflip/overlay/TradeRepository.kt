package com.pocketflip.overlay

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max

object TradeRepository {
    private const val PREFS_NAME = "pocketflip_native_store"
    private const val KEY_SETTINGS = "settings_json"
    private const val KEY_POSITIONS = "positions_json"
    private const val KEY_JOURNAL = "journal_v2_json"  // v2 = one entry per finished trade (old per-sell log is left untouched in prefs)

    private var prefs: SharedPreferences? = null
    var settings: AppSettings = AppSettings()
        private set

    private val positionsMap = LinkedHashMap<String, OpenPosition>()
    private val journalList = ArrayList<ClosedTradeLog>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() = notifyListeners()

    private fun notifyListeners() {
        for (l in listeners) {
            try {
                l.invoke()
            } catch (_: Throwable) {}
        }
    }

    /** Keeps the SOL/USD rate fresh so market caps and PnL are not computed with a stale rate. */
    @Synchronized
    fun setSolUsd(value: Double) {
        if (value <= 5.0 || !value.isFinite()) return
        if (kotlin.math.abs(value - settings.solUsdPrice) < 0.005) return
        settings.solUsdPrice = value
        saveToPrefs()
    }

    @Synchronized
    fun getActiveCa(): String = settings.activeCa.trim()

    @Synchronized
    fun getPosition(ca: String): OpenPosition? = positionsMap[ca]

    @Synchronized
    fun getAllPositions(): List<OpenPosition> = ArrayList(positionsMap.values)

    @Synchronized
    fun getJournal(): List<ClosedTradeLog> = ArrayList(journalList)

    @Synchronized
    fun setActiveCa(ca: String) {
        settings.activeCa = ca.trim()
        saveToPrefs()
        notifyListeners()
    }

    @Synchronized
    fun updateSettings(
        newBalance: Double,
        platformFeePct: Double,
        priorityFeeSol: Double,
        slippagePct: Double,
        buyPresets: List<Double>,
        sellPresets: List<Double>
    ) {
        settings.solBalance = newBalance.coerceAtLeast(0.0)
        settings.platformFeePct = platformFeePct.coerceIn(0.0, 25.0)
        settings.priorityFeeSol = priorityFeeSol.coerceIn(0.0, 2.0)
        settings.slippagePct = slippagePct.coerceIn(0.0, 50.0)
        if (buyPresets.size == 4) settings.buyPresets = buyPresets
        if (sellPresets.size == 4) settings.sellPresets = sellPresets
        saveToPrefs()
        notifyListeners()
    }

    @Synchronized
    fun syncLiveTokenData(token: TokenInfo) {
        if (token.solUsdPrice > 5.0) {
            settings.solUsdPrice = token.solUsdPrice
        }
        val pos = positionsMap[token.ca]
        if (pos != null) {
            pos.lastMc = token.marketCap
            pos.lastPriceUsd = token.priceUsd
            if (token.marketCap > pos.peakMc) pos.peakMc = token.marketCap
        }
        notifyListeners()
    }

    @Synchronized
    fun executeBuy(token: TokenInfo, buySol: Double): Result<OpenPosition> {
        if (token.ca != settings.activeCa || settings.activeCa.isBlank()) {
            return Result.failure(IllegalStateException("Selected coin changed. Reload the current CA before buying"))
        }
        val quoteError = validateTradeQuote(token)
        if (quoteError != null) return Result.failure(IllegalStateException(quoteError))
        if (buySol <= 0.0 || buySol.isNaN() || buySol.isInfinite()) {
            return Result.failure(IllegalArgumentException("Enter a valid SOL buy amount"))
        }
        val totalCostSol = buySol + settings.priorityFeeSol
        if (totalCostSol > settings.solBalance) {
            return Result.failure(
                IllegalStateException(
                    "Insufficient SOL! Need ${String.format("%.3f", totalCostSol)} SOL (incl. fee)"
                )
            )
        }

        val priceUsd = token.priceUsd.coerceAtLeast(0.0000000001)
        val solUsd = settings.solUsdPrice.coerceAtLeast(10.0)
        val feeMult = (1.0 - settings.platformFeePct / 100.0) * (1.0 - settings.slippagePct / 100.0)
        val effectiveSol = buySol * feeMult
        val tokensBought = (effectiveSol * solUsd) / priceUsd

        settings.solBalance = max(0.0, settings.solBalance - totalCostSol)

        val buyFill = Fill(
            side = "BUY",
            timeMs = System.currentTimeMillis(),
            mc = token.marketCap,
            priceUsd = priceUsd,
            sol = totalCostSol
        )

        val existing = positionsMap[token.ca]
        val updated = if (existing == null) {
            OpenPosition(
                ca = token.ca,
                name = token.name,
                symbol = token.symbol,
                imageUrl = token.imageUrl,
                entryMc = token.marketCap,
                entryPriceUsd = priceUsd,
                solInvested = totalCostSol,
                initialSolInvested = totalCostSol,
                tokensHeld = tokensBought,
                remainingPct = 100.0,
                realizedPnlSol = 0.0,
                openedAtMs = System.currentTimeMillis(),
                lastMc = token.marketCap,
                lastPriceUsd = priceUsd,
                peakMc = token.marketCap,
                realizedSolOut = 0.0,
                fills = mutableListOf(buyFill)
            )
        } else {
            val totalTokens = existing.tokensHeld + tokensBought
            val prevWeight = existing.tokensHeld / totalTokens
            val newWeight = tokensBought / totalTokens
            existing.entryMc = existing.entryMc * prevWeight + token.marketCap * newWeight
            existing.entryPriceUsd = existing.entryPriceUsd * prevWeight + priceUsd * newWeight
            existing.tokensHeld = totalTokens
            existing.solInvested += totalCostSol
            existing.initialSolInvested += totalCostSol
            existing.remainingPct = 100.0
            existing.lastMc = token.marketCap
            existing.lastPriceUsd = priceUsd
            if (token.marketCap > existing.peakMc) existing.peakMc = token.marketCap
            existing.fills.add(buyFill)
            existing
        }

        positionsMap[token.ca] = updated
        saveToPrefs()
        notifyListeners()
        return Result.success(updated)
    }

    @Synchronized
    fun executeSell(token: TokenInfo, sellPctInput: Double): Result<SellResult> {
        val pos = positionsMap[token.ca]
            ?: return Result.failure(IllegalStateException("No open position for ${token.symbol}"))
        if (token.ca != settings.activeCa || settings.activeCa.isBlank()) {
            return Result.failure(IllegalStateException("Selected coin changed. Reload the position CA before selling"))
        }
        val quoteError = validateTradeQuote(token)
        if (quoteError != null) return Result.failure(IllegalStateException(quoteError))
        if (token.ca != pos.ca) {
            return Result.failure(IllegalStateException("Selected coin does not match this position"))
        }
        if (sellPctInput.isNaN() || sellPctInput.isInfinite()) {
            return Result.failure(IllegalArgumentException("Enter a valid sell percentage"))
        }

        val pct = sellPctInput.coerceIn(1.0, 100.0)
        // 99.9% and 100% are treated as a true full close; never silently discard the last 0.1%.
        val closing = pct >= 99.9
        val fraction = if (closing) 1.0 else pct / 100.0
        val tokensBefore = pos.tokensHeld.coerceAtLeast(0.0)
        val tokensSold = if (closing) tokensBefore else tokensBefore * fraction
        val solCostBasis = if (closing) pos.solInvested else pos.solInvested * fraction

        val currentPriceUsd = token.priceUsd
        val currentMc = token.marketCap
        val solUsd = settings.solUsdPrice.coerceAtLeast(10.0)

        val grossSolOut = (tokensSold * currentPriceUsd) / solUsd
        val feeMult = (1.0 - settings.platformFeePct / 100.0) * (1.0 - settings.slippagePct / 100.0)
        val netSolOut = max(0.0, grossSolOut * feeMult - settings.priorityFeeSol)

        settings.solBalance += netSolOut

        val slicePnl = netSolOut - solCostBasis
        val multipleX = if (pos.entryMc > 0.0) (currentMc / pos.entryMc) else 1.0
        val now = System.currentTimeMillis()
        val remainingAfter = if (closing) 0.0 else
            (pos.remainingPct * (1.0 - fraction)).coerceIn(0.0, 100.0)

        // Every sell is recorded as a "fill" INSIDE the trade; nothing is added to the journal until the coin is fully sold.
        pos.fills.add(
            Fill(
                side = "SELL",
                timeMs = now,
                mc = currentMc,
                priceUsd = currentPriceUsd,
                sol = netSolOut,
                pct = pct,
                pnlSol = slicePnl,
                remainingAfterPct = remainingAfter
            )
        )
        pos.realizedSolOut += netSolOut
        pos.realizedPnlSol += slicePnl
        if (currentMc > pos.peakMc) pos.peakMc = currentMc

        var tradePnl = pos.realizedPnlSol

        if (closing) {
            val sells = pos.fills.filter { it.side == "SELL" }
            val sellSol = sells.sumOf { it.sol }
            val avgExitMc = if (sellSol > 0.0) sells.sumOf { it.mc * it.sol } / sellSol else currentMc
            val solIn = pos.initialSolInvested
            val solOut = pos.realizedSolOut
            tradePnl = solOut - solIn
            val log = ClosedTradeLog(
                id = "tr_$now",
                ca = pos.ca,
                name = pos.name,
                symbol = pos.symbol,
                imageUrl = if (token.imageUrl.isNotEmpty()) token.imageUrl else pos.imageUrl,
                entryMc = pos.entryMc,
                avgExitMc = avgExitMc,
                peakMc = max(pos.peakMc, max(pos.entryMc, currentMc)),
                solIn = solIn,
                solOut = solOut,
                pnlSol = tradePnl,
                multipleX = if (pos.entryMc > 0.0) avgExitMc / pos.entryMc else 1.0,
                holdDurationMs = (now - pos.openedAtMs).coerceAtLeast(1000L),
                openedAtMs = pos.openedAtMs,
                closedAtMs = now,
                fills = ArrayList(pos.fills)
            )
            journalList.add(0, log)
            positionsMap.remove(pos.ca)
        } else {
            pos.tokensHeld = (tokensBefore - tokensSold).coerceAtLeast(0.0)
            pos.solInvested = (pos.solInvested - solCostBasis).coerceAtLeast(0.0)
            pos.remainingPct = remainingAfter
            pos.lastMc = currentMc
            pos.lastPriceUsd = currentPriceUsd
        }

        saveToPrefs()
        notifyListeners()
        return Result.success(
            SellResult(
                symbol = pos.symbol,
                soldPct = pct,
                solOut = netSolOut,
                slicePnlSol = slicePnl,
                multipleX = multipleX,
                remainingPct = remainingAfter,
                closed = closing,
                tradePnlSol = tradePnl
            )
        )
    }

    private fun validateTradeQuote(token: TokenInfo): String? {
        if (token.ca.length !in 32..44) return "Paste and load a valid Solana coin first"
        if (token.priceUsd <= 0.0 || token.priceUsd.isNaN() || token.priceUsd.isInfinite()) {
            return "No valid price is available for this coin"
        }
        if (token.marketCap <= 0.0 || token.marketCap.isNaN() || token.marketCap.isInfinite()) {
            return "No valid market cap is available for this coin"
        }
        val ageMs = System.currentTimeMillis() - token.updatedAtMs
        if (ageMs < -5_000L || ageMs > 15_000L) {
            return "Price is stale. Waiting for a fresh market quote"
        }
        return null
    }

    @Synchronized
    fun computeUnrealizedPnlSol(pos: OpenPosition, livePriceUsd: Double): Double {
        val solUsd = settings.solUsdPrice.coerceAtLeast(10.0)
        val grossSol = (pos.tokensHeld * livePriceUsd) / solUsd
        val feeMult = (1.0 - settings.platformFeePct / 100.0) * (1.0 - settings.slippagePct / 100.0)
        val netSolVal = max(0.0, grossSol * feeMult - settings.priorityFeeSol)
        return netSolVal - pos.solInvested
    }

    @Synchronized
    fun deleteTrade(id: String) {
        journalList.removeAll { it.id == id }
        saveToPrefs()
        notifyListeners()
    }

    @Synchronized
    fun clearJournal() {
        journalList.clear()
        saveToPrefs()
        notifyListeners()
    }

    private fun fillsToJson(list: List<Fill>): JSONArray {
        val arr = JSONArray()
        for (f in list) {
            arr.put(JSONObject().apply {
                put("side", f.side)
                put("timeMs", f.timeMs)
                put("mc", f.mc)
                put("priceUsd", f.priceUsd)
                put("sol", f.sol)
                put("pct", f.pct)
                put("pnlSol", f.pnlSol)
                put("remainingAfterPct", f.remainingAfterPct)
            })
        }
        return arr
    }

    private fun fillsFromJson(arr: JSONArray?): List<Fill> {
        val out = ArrayList<Fill>()
        if (arr == null) return out
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Fill(
                    side = o.optString("side", "BUY"),
                    timeMs = o.optLong("timeMs", 0L),
                    mc = o.optDouble("mc", 0.0),
                    priceUsd = o.optDouble("priceUsd", 0.0),
                    sol = o.optDouble("sol", 0.0),
                    pct = o.optDouble("pct", 0.0),
                    pnlSol = o.optDouble("pnlSol", 0.0),
                    remainingAfterPct = o.optDouble("remainingAfterPct", 0.0)
                )
            )
        }
        return out
    }

    private fun saveToPrefs() {
        val p = prefs ?: return
        val settingsObj = JSONObject().apply {
            put("solBalance", settings.solBalance)
            put("solUsdPrice", settings.solUsdPrice)
            put("platformFeePct", settings.platformFeePct)
            put("priorityFeeSol", settings.priorityFeeSol)
            put("slippagePct", settings.slippagePct)
            put("activeCa", settings.activeCa)
            put("buyPresets", JSONArray(settings.buyPresets))
            put("sellPresets", JSONArray(settings.sellPresets))
        }

        val posArr = JSONArray()
        for (pos in positionsMap.values) {
            posArr.put(JSONObject().apply {
                put("ca", pos.ca)
                put("name", pos.name)
                put("symbol", pos.symbol)
                put("imageUrl", pos.imageUrl)
                put("entryMc", pos.entryMc)
                put("entryPriceUsd", pos.entryPriceUsd)
                put("solInvested", pos.solInvested)
                put("initialSolInvested", pos.initialSolInvested)
                put("tokensHeld", pos.tokensHeld)
                put("remainingPct", pos.remainingPct)
                put("realizedPnlSol", pos.realizedPnlSol)
                put("openedAtMs", pos.openedAtMs)
                put("lastMc", pos.lastMc)
                put("lastPriceUsd", pos.lastPriceUsd)
                put("peakMc", pos.peakMc)
                put("realizedSolOut", pos.realizedSolOut)
                put("fills", fillsToJson(pos.fills))
            })
        }

        val journalArr = JSONArray()
        for (item in journalList) {
            journalArr.put(JSONObject().apply {
                put("id", item.id)
                put("ca", item.ca)
                put("name", item.name)
                put("symbol", item.symbol)
                put("imageUrl", item.imageUrl)
                put("entryMc", item.entryMc)
                put("avgExitMc", item.avgExitMc)
                put("peakMc", item.peakMc)
                put("solIn", item.solIn)
                put("solOut", item.solOut)
                put("pnlSol", item.pnlSol)
                put("multipleX", item.multipleX)
                put("holdDurationMs", item.holdDurationMs)
                put("openedAtMs", item.openedAtMs)
                put("closedAtMs", item.closedAtMs)
                put("fills", fillsToJson(item.fills))
            })
        }

        p.edit()
            .putString(KEY_SETTINGS, settingsObj.toString())
            .putString(KEY_POSITIONS, posArr.toString())
            .putString(KEY_JOURNAL, journalArr.toString())
            .apply()
    }

    private fun loadFromPrefs() {
        val p = prefs ?: return
        try {
            val sRaw = p.getString(KEY_SETTINGS, null)
            if (!sRaw.isNullOrEmpty()) {
                val o = JSONObject(sRaw)
                val buys = ArrayList<Double>()
                val bArr = o.optJSONArray("buyPresets")
                if (bArr != null && bArr.length() == 4) {
                    for (i in 0 until 4) buys.add(bArr.optDouble(i, 0.5))
                } else {
                    buys.addAll(listOf(0.25, 0.5, 1.0, 2.5))
                }
                val sells = ArrayList<Double>()
                val sArr = o.optJSONArray("sellPresets")
                if (sArr != null && sArr.length() == 4) {
                    for (i in 0 until 4) sells.add(sArr.optDouble(i, 25.0))
                } else {
                    sells.addAll(listOf(25.0, 30.0, 50.0, 100.0))
                }
                settings = AppSettings(
                    solBalance = o.optDouble("solBalance", 10.0),
                    solUsdPrice = o.optDouble("solUsdPrice", 185.0),
                    platformFeePct = o.optDouble("platformFeePct", 1.0),
                    priorityFeeSol = o.optDouble("priorityFeeSol", 0.005),
                    slippagePct = o.optDouble("slippagePct", 1.5),
                    buyPresets = buys,
                    sellPresets = sells,
                    activeCa = o.optString("activeCa", "")
                )
            }

            val posRaw = p.getString(KEY_POSITIONS, null)
            positionsMap.clear()
            if (!posRaw.isNullOrEmpty()) {
                val arr = JSONArray(posRaw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val pos = OpenPosition(
                        ca = o.optString("ca"),
                        name = o.optString("name", "Token"),
                        symbol = o.optString("symbol", "TOK"),
                        imageUrl = o.optString("imageUrl", ""),
                        entryMc = o.optDouble("entryMc", 10000.0),
                        entryPriceUsd = o.optDouble("entryPriceUsd", 0.0001),
                        solInvested = o.optDouble("solInvested", 1.0),
                        initialSolInvested = o.optDouble("initialSolInvested", 1.0),
                        tokensHeld = o.optDouble("tokensHeld", 1000.0),
                        remainingPct = o.optDouble("remainingPct", 100.0),
                        realizedPnlSol = o.optDouble("realizedPnlSol", 0.0),
                        openedAtMs = o.optLong("openedAtMs", System.currentTimeMillis()),
                        lastMc = o.optDouble("lastMc", 10000.0),
                        lastPriceUsd = o.optDouble("lastPriceUsd", 0.0001)
                    )
                    pos.peakMc = o.optDouble("peakMc", pos.lastMc).coerceAtLeast(pos.lastMc)
                    pos.realizedSolOut = if (o.has("realizedSolOut")) {
                        o.optDouble("realizedSolOut", 0.0)
                    } else {
                        max(0.0, (pos.initialSolInvested - pos.solInvested) + pos.realizedPnlSol)
                    }
                    pos.fills.addAll(fillsFromJson(o.optJSONArray("fills")))
                    if (pos.fills.isEmpty()) {
                        pos.fills.add(
                            Fill("BUY", pos.openedAtMs, pos.entryMc, pos.entryPriceUsd, pos.initialSolInvested)
                        )
                    }
                    if (pos.ca.isNotEmpty()) positionsMap[pos.ca] = pos
                }
            }

            val jRaw = p.getString(KEY_JOURNAL, null)
            journalList.clear()
            if (!jRaw.isNullOrEmpty()) {
                val arr = JSONArray(jRaw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    journalList.add(
                        ClosedTradeLog(
                            id = o.optString("id"),
                            ca = o.optString("ca"),
                            name = o.optString("name"),
                            symbol = o.optString("symbol"),
                            imageUrl = o.optString("imageUrl"),
                            entryMc = o.optDouble("entryMc", 0.0),
                            avgExitMc = o.optDouble("avgExitMc", 0.0),
                            peakMc = o.optDouble("peakMc", 0.0),
                            solIn = o.optDouble("solIn", 0.0),
                            solOut = o.optDouble("solOut", 0.0),
                            pnlSol = o.optDouble("pnlSol", 0.0),
                            multipleX = o.optDouble("multipleX", 1.0),
                            holdDurationMs = o.optLong("holdDurationMs", 1000L),
                            openedAtMs = o.optLong("openedAtMs", 0L),
                            closedAtMs = o.optLong("closedAtMs", System.currentTimeMillis()),
                            fills = fillsFromJson(o.optJSONArray("fills"))
                        )
                    )
                }
            }
        } catch (_: Throwable) {}
    }
}
