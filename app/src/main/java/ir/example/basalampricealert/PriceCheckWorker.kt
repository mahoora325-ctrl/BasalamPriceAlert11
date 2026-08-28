package ir.example.basalampricealert

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PriceCheckWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val store = ProductStore(applicationContext)
        val settingsStore = SettingsStore(applicationContext)
        val products = store.getAll()
        if (products.isEmpty()) return Result.success()

        var successCount = 0
        var failCount = 0

        withContext(Dispatchers.IO) {
            for (product in products) {
                val info = BasalamApi.fetchProductInfo(applicationContext, product.productId)
                if (info == null) {
                    failCount++
                    continue
                }
                successCount++
                if (info.title != null) product.title = info.title
                if (info.imageUrl != null) product.imageUrl = info.imageUrl
                if (info.priceToman != null) {
                    val timestamp = JalaliDateUtil.nowFormatted()
                    product.recordPriceIfChanged(info.priceToman, timestamp)
                    product.lastPriceToman = info.priceToman
                    product.lastChecked = timestamp

                    val underThreshold = info.priceToman <= product.thresholdToman
                    if (underThreshold) {
                        // طبق خواسته‌ی کاربر: تا وقتی قیمت زیر سقف است، هر بار که
                        // بررسی می‌شود (چه خودکار، چه با «بررسی فوری») دوباره هشدار بده.
                        NotificationHelper.notifyPriceDrop(applicationContext, product)
                        product.alerted = true
                    } else {
                        // قیمت دوباره بالای سقف رفت؛ برای هشدار بعدی آماده شود
                        product.alerted = false
                    }
                }
                store.update(product)
            }
        }

        settingsStore.setLastCheckResult(successCount, failCount)
        return Result.success()
    }

    companion object {
        const val UNIQUE_WORK_NAME = "basalam_price_check"
        const val UNIQUE_ONE_TIME_WORK_NAME = "basalam_price_check_now"
    }
}
