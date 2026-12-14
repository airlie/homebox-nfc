package io.github.homeboxnfc.homebox

import android.content.Context
import android.os.Build
import io.github.homeboxnfc.data.AccessMode
import io.github.homeboxnfc.data.Prefs
import io.github.homeboxnfc.data.SecretStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class HomeboxException(message: String, val kind: Kind = Kind.OTHER) : Exception(message) {
    /**
     * NETWORK covers anything worth retrying later (no connection, timeouts, 5xx, 429).
     * NOT_CONFIGURED / NEEDS_LOGIN / ACCESS_BLOCKED need the user to fix something in Settings.
     */
    enum class Kind { NOT_CONFIGURED, NEEDS_LOGIN, ACCESS_BLOCKED, NETWORK, NOT_FOUND, OTHER }

    val needsUser: Boolean get() = kind == Kind.NOT_CONFIGURED || kind == Kind.NEEDS_LOGIN || kind == Kind.ACCESS_BLOCKED
}

/** How long the app's Homebox API key lasts. It can be revoked in Homebox at any time. */
private const val API_KEY_DAYS = 5L * 365

/** A node from /entities/tree. [type] is "location" or "item". */
data class TreeNode(
    val id: String,
    val name: String,
    val type: String,
    val children: List<TreeNode>,
) {
    val isLocation: Boolean get() = type == "location"
}

/**
 * Minimal client for the Homebox v0.27+ REST API (the "entities" API, where items and
 * locations are both entities and labels are called tags).
 *
 * Every function does blocking network I/O; call from a background dispatcher.
 */
class HomeboxClient(
    private val context: Context,
    private val prefs: Prefs,
    private val secrets: SecretStore,
) {
    private val json = "application/json".toMediaType() // Homebox matches this exactly; no charset suffix
    private var cachedHttp: Pair<String, OkHttpClient>? = null

    val baseUrl: String get() = prefs.serverUrl.trim().trimEnd('/')

    fun entityUrl(id: String, isLocation: Boolean): String =
        "$baseUrl/${if (isLocation) "location" else "item"}/$id"

    /**
     * Link to Homebox's search for an NFC tag's ID. Written to tags for items added offline: it
     * finds the item once it has been created (the ID is in its NFC Tag field), and the app swaps
     * it for the item's own link later.
     */
    fun searchUrl(uid: String): String = "$baseUrl/items?q=${enc(uid)}"

    /** The current or previous address [url] belongs to, if it links to an item or location page (or a tag search). */
    private fun baseOf(url: String): String? = (listOf(baseUrl) + prefs.previousBases)
        .filter { it.isNotBlank() }
        .firstOrNull {
            url.startsWith("$it/item/", ignoreCase = true) || url.startsWith("$it/location/", ignoreCase = true) ||
                url.startsWith("$it/items?q=", ignoreCase = true)
        }

    /** The tag ID in a [searchUrl] link on this Homebox (current or a previous address), or null. */
    fun parseSearchUrl(url: String): String? {
        val base = baseOf(url) ?: return null
        val rest = url.substring(base.length)
        if (!rest.startsWith("/items?q=", ignoreCase = true)) return null
        val q = rest.substring("/items?q=".length).substringBefore('&').substringBefore('#')
        return java.net.URLDecoder.decode(q, "UTF-8").trim().takeIf { it.isNotEmpty() }
    }

    /** True if [url] points at an item or location page on this Homebox (current or a previous address). */
    fun isHomeboxUrl(url: String): Boolean = baseOf(url) != null

    /** If [url] uses a previous Homebox address, the same link on the current address. Otherwise null. */
    fun currentAddressFor(url: String): String? {
        val base = baseOf(url) ?: return null
        if (baseUrl.isBlank() || base == baseUrl) return null
        return baseUrl + url.substring(base.length)
    }

    val hasToken: Boolean get() = !secrets[SecretStore.HOMEBOX_TOKEN].isNullOrBlank()

    /** A login is saved and Homebox hasn't turned it down, nor has it passed its expiry date. */
    val loginWorks: Boolean
        get() = hasToken && !prefs.homeboxLoginRejected &&
            prefs.homeboxLoginExpires.let { it == 0L || it > System.currentTimeMillis() }

    private fun saveLogin(token: String, expiresAt: String?) {
        secrets[SecretStore.HOMEBOX_TOKEN] = token
        prefs.homeboxLoginRejected = false
        prefs.homeboxLoginExpires = expiresAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
    }

    // ---- auth ---------------------------------------------------------------------------

    fun status(): JSONObject = JSONObject(call("GET", "/status", auth = false))

    /** e.g. "v0.27.1", or null if the server didn't say. */
    fun serverVersion(): String? = status().optJSONObject("build")?.optString("version")?.takeIf { it.isNotBlank() }

    /**
     * Logs in with username/password, then swaps the session for a long-lived API key named
     * "homebox-nfc (<phone model>)" so you don't have to log in again when the session expires.
     * The password is never stored.
     */
    fun login(username: String, password: String): String {
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .put("stayLoggedIn", true)
        val reply = JSONObject(call("POST", "/users/login", body, auth = false))
        val session = reply.optString("token")
        if (session.isBlank()) throw HomeboxException("Homebox didn't return a login token.")
        saveLogin(session, reply.optString("expiresAt").ifBlank { null })

        return try {
            // Homebox makes API keys expire after 30 days unless told otherwise.
            val expires = java.time.Instant.now().plus(java.time.Duration.ofDays(API_KEY_DAYS)).toString()
            val created = JSONObject(
                call(
                    "POST", "/users/self/api-keys",
                    JSONObject().put("name", "homebox-nfc (${Build.MODEL})").put("expiresAt", expires),
                )
            )
            val apiKey = created.optString("token")
            if (apiKey.isNotBlank()) {
                saveLogin(apiKey, created.optString("expiresAt").ifBlank { null })
                "Logged in (using an API key named \"homebox-nfc (${Build.MODEL})\")"
            } else {
                "Logged in (session token)"
            }
        } catch (e: HomeboxException) {
            "Logged in (session token; API key creation failed: ${e.message})"
        }
    }

    fun setApiKey(key: String) = saveLogin(key.trim(), null)

    fun logout() {
        secrets[SecretStore.HOMEBOX_TOKEN] = null
        prefs.homeboxLoginRejected = false
        prefs.homeboxLoginExpires = 0L
    }

    /** Returns the logged-in user's name; a cheap end-to-end check of URL, access and auth. */
    fun whoAmI(): String {
        val user = JSONObject(call("GET", "/users/self")).optJSONObject("item")
        return user?.optString("name")?.takeIf { it.isNotBlank() } ?: user?.optString("email").orEmpty()
    }

    // ---- reads --------------------------------------------------------------------------

    fun tree(): List<TreeNode> = parseTree(JSONArray(call("GET", "/entities/tree?withItems=true")))

    private fun parseTree(array: JSONArray): List<TreeNode> = (0 until array.length()).map { i ->
        val o = array.getJSONObject(i)
        TreeNode(
            id = o.getString("id"),
            name = o.optString("name"),
            type = o.optString("type"),
            children = o.optJSONArray("children")?.let { parseTree(it) } ?: emptyList(),
        )
    }

    /** IDs of every entity carrying the given Homebox tag. */
    fun entityIdsWithTag(tagId: String): Set<String> {
        val ids = mutableSetOf<String>()
        var page = 1
        while (page <= 500) {
            val o = JSONObject(call("GET", "/entities?tags=${enc(tagId)}&page=$page&pageSize=100"))
            val items = o.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) ids += items.getJSONObject(i).getString("id")
            if (items.length() == 0 || ids.size >= o.optInt("total", 0)) break
            page++
        }
        return ids
    }

    /** Finds the tag by name (case-insensitive) or returns null. */
    fun findTag(name: String): String? {
        val tags = JSONArray(call("GET", "/tags"))
        for (i in 0 until tags.length()) {
            val t = tags.getJSONObject(i)
            if (t.optString("name").equals(name, ignoreCase = true)) return t.getString("id")
        }
        return null
    }

    fun ensureTag(name: String): String = findTag(name) ?: JSONObject(
        call(
            "POST", "/tags",
            JSONObject()
                .put("name", name)
                .put("description", "Has an NFC tag (written by homebox-nfc)")
        )
    ).getString("id")

    fun getEntity(id: String): JSONObject = JSONObject(call("GET", "/entities/${enc(id)}"))

    /** The parts of an entity this app cares about. */
    fun entityInfo(id: String): EntityInfo = EntityInfo.from(getEntity(id))

    /**
     * The entity whose [field] holds the tag ID [uid] (an item added offline, once created), or
     * null. Uses Homebox's search, which looks in custom fields, then checks the field exactly.
     */
    fun findByNfcUid(uid: String, field: String): String? {
        val o = JSONObject(call("GET", "/entities?q=${enc(uid)}&pageSize=20"))
        val items = o.optJSONArray("items") ?: return null
        for (i in 0 until items.length()) {
            val id = items.getJSONObject(i).optString("id").ifBlank { null } ?: continue
            if (entityInfo(id).field(field)?.equals(uid, ignoreCase = true) == true) return id
        }
        return null
    }

    /** Parses ".../item/<id>" or ".../location/<id>" on this server into (isLocation, id). */
    fun parseEntityUrl(url: String): Pair<Boolean, String>? {
        val base = baseOf(url) ?: return null
        if (parseSearchUrl(url) != null) return null
        val parts = url.substring(base.length + 1).substringBefore('?').substringBefore('#').split('/')
        val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return parts[0].equals("location", ignoreCase = true) to id
    }

    // ---- writes -------------------------------------------------------------------------

    /**
     * PATCH only touches what's given: [parentId] moves the entity (clearing any location
     * override when the new parent is a location), [locationId] sets an override, [tagIds]
     * replaces the tag list.
     */
    fun patch(id: String, parentId: String? = null, locationId: String? = null, tagIds: List<String>? = null) {
        val body = JSONObject().put("id", id)
        parentId?.let { body.put("parentId", it) }
        locationId?.let { body.put("locationId", it) }
        tagIds?.let { body.put("tagIds", JSONArray(it)) }
        call("PATCH", "/entities/${enc(id)}", body)
    }

    /** Creates an item (Homebox's default entry type) inside [parentId]. Returns the new id. */
    fun createItem(name: String, parentId: String): String = JSONObject(
        call("POST", "/entities", JSONObject().put("name", name).put("parentId", parentId))
    ).getString("id")

    /**
     * An entry directly inside [parentId] called [name] that isn't in [known] (the saved data),
     * i.e. one created since. Used to tell whether a create whose reply was lost went through.
     */
    fun newChildNamed(parentId: String, name: String, known: io.github.homeboxnfc.ui.TreeIndex?): String? {
        fun find(nodes: List<TreeNode>): TreeNode? {
            for (n in nodes) {
                if (n.id == parentId) return n
                find(n.children)?.let { return it }
            }
            return null
        }
        val parent = find(tree()) ?: return null
        return parent.children.firstOrNull { it.name == name && known?.get(it.id) == null }?.id
    }

    /** Uploads a JPEG as the entry's primary photo. */
    fun uploadPhoto(id: String, file: java.io.File) {
        val body = okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("name", file.name)
            .addFormDataPart("type", "photo")
            .addFormDataPart("primary", "true")
            .addFormDataPart("file", file.name, file.asRequestBody("image/jpeg".toMediaType()))
            .build()
        call("POST", "/entities/${enc(id)}/attachments", raw = body)
    }

    /** Sets custom text fields (adding them if missing) while preserving everything else. */
    fun setTextFields(id: String, values: Map<String, String>) = update(id, setFields = values)

    /**
     * One full update (PUT) that keeps everything not mentioned: custom text fields to set or
     * delete, and optionally a new name, archiving, and Sold to / Sold date. Does nothing if
     * there's nothing to change.
     */
    fun update(
        id: String,
        setFields: Map<String, String> = emptyMap(),
        clearFields: Collection<String> = emptyList(),
        name: String? = null,
        archive: Boolean = false,
        soldTo: String? = null,
        soldDate: String? = null,
    ) {
        if (setFields.isEmpty() && clearFields.isEmpty() && name == null && !archive && soldTo == null) return
        val u = toUpdate(getEntity(id), setFields)
        if (clearFields.isNotEmpty()) {
            val kept = JSONArray()
            val fields = u.getJSONArray("fields")
            for (i in 0 until fields.length()) {
                val f = fields.getJSONObject(i)
                if (clearFields.none { it.equals(f.optString("name"), ignoreCase = true) }) kept.put(f)
            }
            u.put("fields", kept)
        }
        name?.let { u.put("name", it) }
        if (archive) u.put("archived", true)
        soldTo?.let { u.put("soldTo", it) }
        soldDate?.let { u.put("soldDate", it + "T00:00:00Z") }
        call("PUT", "/entities/${enc(id)}", u)
    }

    /**
     * Builds a full EntityUpdate from an EntityOut. PUT replaces every field, so we start from
     * the server's own copy and only rename the edge fields, which keeps everything else intact.
     */
    private fun toUpdate(e: JSONObject, values: Map<String, String>): JSONObject {
        val u = JSONObject(e.toString())
        for (k in listOf(
            "tags", "parent", "location", "entityType", "attachments", "children",
            "createdAt", "updatedAt", "imageId", "thumbnailId", "itemCount", "totalPrice",
        )) u.remove(k)

        u.put("tagIds", JSONArray(idsOf(e.optJSONArray("tags"))))
        e.optJSONObject("parent")?.optString("id")?.takeIf { it.isNotBlank() }?.let { u.put("parentId", it) }
        e.optJSONObject("entityType")?.optString("id")?.takeIf { it.isNotBlank() }?.let { u.put("entityTypeId", it) }
        // locationId is only present when the entity has its own location override; keep it as-is.
        if (u.optString("locationId").isBlank()) u.remove("locationId")

        val fields = e.optJSONArray("fields") ?: JSONArray()
        val newFields = JSONArray()
        val remaining = values.toMutableMap()
        for (i in 0 until fields.length()) {
            val f = JSONObject(fields.getJSONObject(i).toString())
            val key = remaining.keys.firstOrNull { it.equals(f.optString("name"), ignoreCase = true) }
            if (key != null) {
                f.put("type", "text").put("textValue", remaining.remove(key))
            }
            newFields.put(f)
        }
        for ((name, value) in remaining) {
            newFields.put(JSONObject().put("name", name).put("type", "text").put("textValue", value))
        }
        u.put("fields", newFields)
        return u
    }

    // ---- plumbing -----------------------------------------------------------------------

    private fun call(
        method: String,
        path: String,
        body: JSONObject? = null,
        auth: Boolean = true,
        raw: okhttp3.RequestBody? = null,
    ): String {
        if (baseUrl.isBlank()) {
            throw HomeboxException("Set your Homebox address in Settings first.", HomeboxException.Kind.NOT_CONFIGURED)
        }
        val rb = Request.Builder()
            .url("$baseUrl/api/v1$path")
            .header("Accept", "application/json")

        when (prefs.accessMode) {
            AccessMode.SERVICE_TOKEN -> {
                rb.header("CF-Access-Client-Id", prefs.cfClientId)
                rb.header("CF-Access-Client-Secret", secrets[SecretStore.CF_CLIENT_SECRET].orEmpty())
            }
            AccessMode.BROWSER_COOKIE -> secrets[SecretStore.CF_COOKIE]?.let {
                rb.header("Cookie", "CF_Authorization=$it")
            }
            else -> Unit
        }

        if (auth) {
            val token = secrets[SecretStore.HOMEBOX_TOKEN]
            if (token.isNullOrBlank()) {
                throw HomeboxException("Log in to Homebox in Settings.", HomeboxException.Kind.NEEDS_LOGIN)
            }
            rb.header("Authorization", if (token.startsWith("Bearer ")) token else "Bearer $token")
        }

        val requestBody = when {
            raw != null -> raw
            body != null -> body.toString().toByteArray(Charsets.UTF_8).toRequestBody(json)
            method in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody(json)
            else -> null
        }
        rb.method(method, requestBody)

        val response = try {
            http().newCall(rb.build()).execute()
        } catch (e: HomeboxException) {
            throw e
        } catch (e: IOException) {
            throw HomeboxException(
                "Can't reach Homebox (${e.message ?: e.javaClass.simpleName}).",
                HomeboxException.Kind.NETWORK,
            )
        }

        response.use { r ->
            val text = r.body?.string().orEmpty()
            val contentType = r.header("Content-Type").orEmpty()
            if (r.code in 300..399) {
                val location = r.header("Location").orEmpty()
                if ("cloudflareaccess.com" in location || "/cdn-cgi/access" in location) throw accessBlocked()
                throw HomeboxException("Unexpected redirect to $location. Check the Homebox address.")
            }
            // Checked before the HTML test: Cloudflare's 52x error pages are HTML too.
            if (r.code >= 500 || r.code == 408 || r.code == 429) {
                throw HomeboxException("Homebox is unavailable right now (${r.code}).", HomeboxException.Kind.NETWORK)
            }
            if (contentType.startsWith("text/html")) throw accessBlocked()
            if (r.code == 404) throw HomeboxException("Not found in Homebox (it may have been deleted).", HomeboxException.Kind.NOT_FOUND)
            if (r.code == 401) {
                throw if (auth) {
                    prefs.homeboxLoginRejected = true
                    HomeboxException("Homebox login expired. Log in again in Settings.", HomeboxException.Kind.NEEDS_LOGIN)
                } else {
                    HomeboxException("Homebox rejected the username or password.", HomeboxException.Kind.NEEDS_LOGIN)
                }
            }
            if (!r.isSuccessful) throw HomeboxException("Homebox returned ${r.code}: ${errorText(text)}")
            return text
        }
    }

    private fun accessBlocked() = HomeboxException(
        when (prefs.accessMode) {
            AccessMode.BROWSER_COOKIE ->
                if (secrets[SecretStore.CF_COOKIE].isNullOrBlank()) "Not signed in to Cloudflare. Sign in to reach Homebox."
                else "Your Cloudflare sign-in has expired. Sign in again to reach Homebox."
            AccessMode.CLIENT_CERT -> "Cloudflare Access didn't accept the client certificate. Check it in Settings."
            AccessMode.SERVICE_TOKEN -> "Cloudflare Access didn't accept the service token. Check it in Settings."
            AccessMode.NONE -> "Cloudflare Access is blocking the app. Choose a way past it in Settings."
        },
        HomeboxException.Kind.ACCESS_BLOCKED,
    )

    @Synchronized
    fun resetConnection() {
        cachedHttp = null
    }

    @Synchronized
    private fun http(): OkHttpClient {
        val key = "${prefs.accessMode}|${prefs.certAlias}"
        cachedHttp?.let { (k, client) -> if (k == key) return client }

        val builder = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)

        if (prefs.accessMode == AccessMode.CLIENT_CERT) {
            val alias = prefs.certAlias
            if (alias.isBlank()) {
                throw HomeboxException("Choose a client certificate in Settings.", HomeboxException.Kind.NOT_CONFIGURED)
            }
            val keyManager = KeyChainKeyManager.load(context, alias)
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(arrayOf(keyManager), arrayOf(trustManager), null)
            builder.sslSocketFactory(ssl.socketFactory, trustManager)
        }

        return builder.build().also { cachedHttp = key to it }
    }

    private fun errorText(body: String): String = try {
        JSONObject(body).optString("error").ifBlank { body.take(200) }
    } catch (e: JSONException) {
        body.take(200)
    }

    private fun idsOf(array: JSONArray?): List<String> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
        }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
