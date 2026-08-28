package ir.example.basalampricealert

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ProductInfo(val title: String?, val priceToman: Long?, val imageUrl: String?)

/** یک نتیجه‌ی خام جستجو، قبل از افزوده شدن به فهرست پایش. */
data class SearchResultItem(
    val productId: String,
    val title: String?,
    val priceToman: Long?,
    val imageUrl: String?
)

/**
 * این کلاینت از «سلام API» - درگاه رسمی و یکپارچه‌ی توسعه‌دهندگان باسلام
 * (https://openapi.basalam.com) - استفاده می‌کند. برخلاف اپ دیجی‌کالا، این
 * API رسمی است ولی برای هر درخواست به یک Access Token نیاز دارد که کاربر
 * باید یک‌بار از پنل developers.basalam.com بگیرد و در تنظیمات همین اپ وارد
 * کند (فقط روی خود گوشی ذخیره می‌شود، نه در کد).
 *
 * ساختار دقیق JSON پاسخ‌ها در مستندات عمومی کامل نبود، پس پارس کردن با چند
 * مسیر احتمالی و به‌صورت defensive انجام شده؛ اگر در آینده کار نکرد، از
 * ابزار عیب‌یابیِ صفحه‌ی تنظیمات، پاسخ خام را بگیرید و تابع‌های parse این
 * فایل را اصلاح کنید.
 */
object BasalamApi {

    private const val TAG = "BasalamApi"
    private const val BASE_URL = "https://openapi.basalam.com/v1"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** از روی لینک کامل محصول یا فقط عدد، شناسه‌ی عددی محصول را استخراج می‌کند. */
    fun extractProductId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.matches(Regex("^\\d+$"))) return trimmed
        val match = Regex("[-/]p?-?(\\d{4,})").find(trimmed)
        if (match != null) return match.groupValues[1]
        val anyNumber = Regex("(\\d{4,})").find(trimmed)
        return anyNumber?.groupValues?.get(1)
    }

    private fun authHeader(context: Context): String? {
        val token = SettingsStore(context).getAccessToken()
        return if (token.isNullOrBlank()) null else "Bearer $token"
    }

    private data class RawResponse(val code: Int, val body: String)

    private fun executeGet(url: String, auth: String): RawResponse {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", auth)
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            return RawResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun executePost(url: String, auth: String, jsonBody: String): RawResponse {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", auth)
            .header("Accept", "application/json")
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            return RawResponse(response.code, response.body?.string().orEmpty())
        }
    }

    /** درخواست همزمان (synchronous) - باید از یک ترد پس‌زمینه/Coroutine IO صدا زده شود. */
    fun fetchProductInfo(context: Context, productId: String): ProductInfo? {
        val auth = authHeader(context)
        if (auth == null) {
            Log.w(TAG, "توکن دسترسی باسلام تنظیم نشده است")
            return null
        }
        val url = "$BASE_URL/products/$productId"
        return try {
            val res = executeGet(url, auth)
            if (res.code !in 200..299) {
                Log.w(TAG, "HTTP ${res.code} برای محصول $productId: ${res.body}")
                return null
            }
            parseProductJson(res.body)
        } catch (e: Exception) {
            Log.e(TAG, "خطا در دریافت اطلاعات محصول $productId", e)
            null
        }
    }

    /**
     * جستجوی محصول بر اساس نام/عبارت. در صورت خطا یا نبود نتیجه، فهرست خالی
     * برمی‌گرداند (نه null) تا UI ساده‌تر بماند.
     *
     * توجه: طبق تست واقعی، درخواست GET به «products/search?q=...» با خطای
     * «invalid product ID» رد می‌شود - به‌نظر می‌رسد گیت‌وی باسلام این مسیر را
     * با الگوی «products/{id}» اشتباه می‌گیرد. برای همین ابتدا GET را امتحان
     * می‌کنیم و اگر با همین خطای مشخص رد شد، به POST (با بدنه‌ی JSON) سوییچ
     * می‌کنیم که الگوی رایج دیگری برای endpoint های جستجوست.
     * درخواست همزمان (synchronous) است - باید از یک ترد پس‌زمینه/Coroutine IO صدا زده شود.
     */
    fun searchProducts(context: Context, query: String): List<SearchResultItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val auth = authHeader(context) ?: return emptyList()

        return try {
            val res = searchWithFallback(auth, trimmed)
            if (res.code !in 200..299) {
                Log.w(TAG, "HTTP ${res.code} برای جستجوی «$trimmed»: ${res.body}")
                emptyList()
            } else {
                parseSearchJson(res.body)
            }
        } catch (e: Exception) {
            Log.e(TAG, "خطا در جستجوی «$trimmed»", e)
            emptyList()
        }
    }

    private fun looksLikeRoutingCollision(res: RawResponse): Boolean {
        return res.code == 400 && res.body.contains("invalid product ID", ignoreCase = true)
    }

    /** ابتدا GET را امتحان می‌کند؛ اگر به تصادم مسیر با products/{id} برخورد کرد، POST را امتحان می‌کند. */
    private fun searchWithFallback(auth: String, query: String): RawResponse {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val getUrl = "$BASE_URL/products/search?q=$encoded"
        val getResult = executeGet(getUrl, auth)
        if (!looksLikeRoutingCollision(getResult)) {
            return getResult
        }

        Log.i(TAG, "GET با تصادم مسیر مواجه شد؛ در حال امتحان POST برای جستجو...")
        val postUrl = "$BASE_URL/products/search"
        val jsonBody = JSONObject().put("q", query).toString()
        return executePost(postUrl, auth, jsonBody)
    }

    /**
     * طبق بازخورد واقعی کاربر (قیمت نمایشی دقیقاً ۱۰ برابر قیمت واقعی بود)،
     * primary_price/price در پاسخ باسلام هم مثل دیجی‌کالا به «ریال» است، نه
     * تومان - پس باید بر ۱۰ تقسیم شود.
     */
    private fun parsePriceToman(obj: JSONObject): Long? {
        val rial = when {
            obj.has("primary_price") -> obj.optLong("primary_price", -1L).let { if (it >= 0) it else null }
            obj.has("price") -> obj.optLong("price", -1L).let { if (it >= 0) it else null }
            else -> null
        }
        return rial?.let { it / 10 }
    }

    /**
     * برای عیب‌یابی: پاسخ خام محصول را (بدون پارس‌کردن) برمی‌گرداند تا در
     * صفحه‌ی تنظیمات نمایش داده و برای اصلاح دقیق‌تر parseProductJson استفاده شود.
     * درخواست همزمان است - از ترد پس‌زمینه صدا بزنید.
     */
    fun fetchRawProductJson(context: Context, productId: String): String {
        val auth = authHeader(context) ?: return "خطا: اول از تنظیمات، توکن دسترسی را وارد کنید."
        val url = "$BASE_URL/products/$productId"
        return try {
            val res = executeGet(url, auth)
            "HTTP ${res.code}\nURL: $url\n\n${res.body}"
        } catch (e: Exception) {
            "خطا: ${e.message}\n\n(اگه «timeout» است، احتمالاً یک مشکل شبکه‌ی موقتی روی گوشی/اینترنت بوده - دوباره امتحان کنید)"
        }
    }

    /** مثل fetchRawProductJson ولی برای جستجو - و هر دو تلاش GET و POST (در صورت لزوم) را نشان می‌دهد. */
    fun fetchRawSearchJson(context: Context, query: String): String {
        val auth = authHeader(context) ?: return "خطا: اول از تنظیمات، توکن دسترسی را وارد کنید."
        val trimmed = query.trim()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val getUrl = "$BASE_URL/products/search?q=$encoded"
        return try {
            val getResult = executeGet(getUrl, auth)
            val sb = StringBuilder()
            sb.append("--- تلاش ۱: GET ---\n")
            sb.append("HTTP ${getResult.code}\nURL: $getUrl\n\n${getResult.body}\n")

            if (looksLikeRoutingCollision(getResult)) {
                val postUrl = "$BASE_URL/products/search"
                val jsonBody = JSONObject().put("q", trimmed).toString()
                val postResult = executePost(postUrl, auth, jsonBody)
                sb.append("\n--- تلاش ۲: POST (چون GET با خطای شناسه‌ی نامعتبر رد شد) ---\n")
                sb.append("HTTP ${postResult.code}\nURL: $postUrl\nBody: $jsonBody\n\n${postResult.body}")
            }
            sb.toString()
        } catch (e: Exception) {
            "خطا: ${e.message}"
        }
    }

    private fun parseTitle(obj: JSONObject): String? = when {
        obj.has("name") && !obj.isNull("name") -> obj.getString("name")
        obj.has("title") && !obj.isNull("title") -> obj.getString("title")
        else -> null
    }

    private fun parseImageUrl(obj: JSONObject): String? {
        val photoKeys = listOf("photo", "main_photo", "cover", "thumbnail", "image")
        for (key in photoKeys) {
            val photo = obj.optJSONObject(key)
            if (photo != null) {
                for (sizeKey in listOf("MEDIUM", "LARGE", "SMALL", "medium", "large", "original")) {
                    val sized = photo.optJSONObject(sizeKey)?.optString("url", null)
                    if (sized != null) return sized
                }
                val direct = photo.optString("url", null)
                if (direct != null) return direct
            }
            val asString = obj.optString(key, null)
            if (asString != null && (asString.startsWith("http"))) return asString
        }

        val arrayKeys = listOf("photos", "images", "gallery")
        for (key in arrayKeys) {
            val arr = obj.optJSONArray(key)
            if (arr != null && arr.length() > 0) {
                val first = arr.optJSONObject(0)
                if (first != null) {
                    for (sizeKey in listOf("MEDIUM", "LARGE", "SMALL", "medium", "large", "original")) {
                        val sized = first.optJSONObject(sizeKey)?.optString("url", null)
                        if (sized != null) return sized
                    }
                    val direct = first.optString("url", null)
                    if (direct != null) return direct
                } else {
                    val directStr = arr.optString(0, null)
                    if (directStr != null && directStr.startsWith("http")) return directStr
                }
            }
        }
        return null
    }

    private fun parseProductJson(raw: String): ProductInfo? {
        return try {
            val root = JSONObject(raw)
            val product = root.optJSONObject("data") ?: root

            ProductInfo(
                title = parseTitle(product),
                priceToman = parsePriceToman(product),
                imageUrl = parseImageUrl(product)
            )
        } catch (e: Exception) {
            Log.e(TAG, "خطا در پارس JSON محصول: $raw", e)
            null
        }
    }

    private fun parseSearchJson(raw: String): List<SearchResultItem> {
        val results = mutableListOf<SearchResultItem>()
        try {
            val root = JSONObject(raw)
            val data = root.optJSONObject("data") ?: root
            val products = data.optJSONArray("products")
                ?: data.optJSONArray("data")
                ?: data.optJSONArray("results")
                ?: data.optJSONArray("items")
                ?: root.optJSONArray("data")
                ?: root.optJSONArray("products")
                ?: root.optJSONArray("results")
                ?: return results

            for (i in 0 until products.length()) {
                val product = products.optJSONObject(i) ?: continue
                val id = product.optLong("id", -1L)
                if (id <= 0) continue

                results.add(
                    SearchResultItem(
                        productId = id.toString(),
                        title = parseTitle(product),
                        priceToman = parsePriceToman(product),
                        imageUrl = parseImageUrl(product)
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "خطا در پارس JSON جستجو: $raw", e)
        }
        return results
    }
}
