package tv.orbit.shield

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class GostexAgentError { INPUT, AUTH, MODEL, RATE_LIMIT, NETWORK, RESPONSE, STORAGE, LIMIT, PI_SETUP }

// Never attach the provider's raw response, URL, credentials or underlying exception.
internal class GostexAgentException(val reason: GostexAgentError) : Exception(reason.name)

internal class GostexAgentCredentials(val apiKey: String, val model: String) {
    fun validate() {
        if (apiKey.length !in 1..512 || apiKey.any { it !in '!'..'~' } ||
            !validAgentModel(model) || model == apiKey
        ) throw GostexAgentException(GostexAgentError.INPUT)
    }
}

private val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
internal fun validAgentModel(value: String) = modelId.matches(value) && !value.startsWith("sk-", ignoreCase = true)

// commit() updates the in-process preference even when persistence fails. Restore that
// choice before the panel reloads, including the invalid state of a damaged Pi selection.
@Synchronized
internal fun commitAgentChoice(context: Context, name: String, value: String?) {
    val prefs = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
    val previous = try { prefs.getString(name, null) } catch (_: ClassCastException) { "" }
    if (previous == value) return
    fun write(choice: String?): Boolean {
        val edit = prefs.edit()
        if (choice == null) edit.remove(name) else edit.putString(name, choice)
        return edit.commit()
    }
    if (!runCatching { write(value) }.getOrDefault(false)) {
        runCatching { write(previous) }
        throw GostexAgentException(GostexAgentError.STORAGE)
    }
}

/** All calls perform disk or Keystore IO. Only the model preference belongs in orbit. */
internal object GostexAgentConnection {
    const val DEFAULT_MODEL = "gpt-6.3-astra"
    private const val MODEL = "agent.model"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "gostex.agent.v1"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, ALIAS))
    private fun prefs(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
    private fun store() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    @Synchronized
    fun selectedModel(context: Context): String {
        val saved = try { prefs(context).getString(MODEL, null) } catch (_: ClassCastException) { null }
        return saved?.takeIf(::validAgentModel) ?: DEFAULT_MODEL
    }

    @Synchronized
    fun selectModel(context: Context, model: String) {
        if (!validAgentModel(model)) throw GostexAgentException(GostexAgentError.INPUT)
        commitAgentChoice(context, MODEL, model)
    }

    private fun newKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    @Synchronized
    fun read(context: Context): GostexAgentCredentials? = try {
        val source = file(context)
        val bytes = source.openRead().use { input ->
            check(input.channel.size() in 29L..540L)
            input.readBytes()
        }
        val cipher = Cipher.getInstance(CIPHER)
        val key = store().getKey(ALIAS, null) as SecretKey
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
        val plaintext = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        val token = try { String(plaintext, Charsets.UTF_8) } finally { plaintext.fill(0) }
        GostexAgentCredentials(token, selectedModel(context)).also { it.validate() }
    } catch (_: Exception) {
        // A lost Keystore entry or corrupt ciphertext requires a fresh connection.
        null
    }

    @Synchronized
    fun save(context: Context, apiKey: String, model: String) {
        GostexAgentCredentials(apiKey, model).validate()
        try {
            // Each editor changes one field. A model edit never replaces the key, and
            // a stale edit must not replace both parts of a connection at once.
            if (selectedModel(context) != model) {
                check(read(context)?.apiKey == apiKey)
                selectModel(context, model)
                return
            }
            // Pin an implicit default on first use before touching the existing file.
            selectModel(context, model)
            val key = store().getKey(ALIAS, null) as? SecretKey ?: newKey()
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            check(iv.size == IV_BYTES)
            val plain = apiKey.toByteArray()
            val sealed = try { cipher.doFinal(plain) } finally { plain.fill(0) }
            val target = file(context)
            val output = target.startWrite()
            try {
                output.write(iv)
                output.write(sealed)
                target.finishWrite(output)
            } catch (failure: Exception) {
                target.failWrite(output)
                throw failure
            }
            check(read(context)?.let { it.apiKey == apiKey && it.model == model } == true)
        } catch (_: Exception) {
            throw GostexAgentException(GostexAgentError.STORAGE)
        }
    }

    @Synchronized
    fun disconnect(context: Context) {
        try {
            val target = file(context)
            try { target.delete() } finally { store().deleteEntry(ALIAS) }
            check(!target.baseFile.exists())
            // Preserve the owner's non-secret model selection for a future connection.
        } catch (_: Exception) {
            throw GostexAgentException(GostexAgentError.STORAGE)
        }
    }
}
