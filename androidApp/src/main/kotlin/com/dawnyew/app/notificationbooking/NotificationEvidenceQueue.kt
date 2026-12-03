package com.dawnyew.app.notificationbooking

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.dawnyew.core.NotificationEvidence
import com.dawnyew.core.replayIdentity
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** Only normalized evidence goes to this credential-protected, non-backed-up spool. All methods run on a serial worker. */
internal class NotificationEvidenceQueue(context: Context) {
    private val root = File(context.noBackupFilesDir, "notification-booking-held")
    private val alias = "com.dawnyew.notification-booking.held-v1"
    private val codec = Json { ignoreUnknownKeys = true }
    data class Item(val file: File, val dataset: String, val binding: String, val evidence: NotificationEvidence)
    enum class Admission { NEW, ALREADY_HELD, ALREADY_DELIVERED, FULL }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun id(value: NotificationEvidence, binding: String) =
        hashFields(binding, codec.encodeToString(NotificationEvidence.serializer(), value.replayIdentity()))

    private fun sourceDir(dataset: String, pkg: String) = File(File(root, hashFields(dataset)), hashFields(pkg))

    fun add(dataset: String, binding: String, evidence: NotificationEvidence): Pair<Admission, File> {
        val dir = File(sourceDir(dataset, evidence.sourcePackage), hashFields(binding))
        val stem = id(evidence, binding)
        val file = File(dir, "$stem.pending")
        if (File(dir, "$stem.seen").exists()) return Admission.ALREADY_DELIVERED to file
        if (file.exists()) return Admission.ALREADY_HELD to file
        if (pendingFiles(dataset).take(MAX_PENDING).count() >= MAX_PENDING) return Admission.FULL to file
        check(dir.mkdirs() || dir.isDirectory)
        val clear = JSONObject().put("dataset", dataset).put("binding", binding)
            .put("evidence", codec.encodeToString(NotificationEvidence.serializer(), evidence)).toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(stem.toByteArray()) }
        val sealed = try { cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try { out.write(sealed); atomic.finishWrite(out) } catch (error: Exception) { atomic.failWrite(out); throw error }
        return Admission.NEW to file
    }

    fun pendingFiles(dataset: String): Sequence<File> = File(root, hashFields(dataset)).walkTopDown().filter { it.extension == "pending" }

    fun read(file: File): Item {
        require(file.length() in 29..131072)
        val sealed = AtomicFile(file).readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12)); updateAAD(file.nameWithoutExtension.toByteArray())
        }
        val clear = cipher.doFinal(sealed, 12, sealed.size - 12)
        try {
            val data = JSONObject(clear.toString(Charsets.UTF_8))
            return Item(file, data.getString("dataset"), data.getString("binding"),
                codec.decodeFromString(NotificationEvidence.serializer(), data.getString("evidence")))
        } finally { clear.fill(0) }
    }

    fun delivered(file: File) {
        val dir = checkNotNull(file.parentFile)
        // An empty acknowledgement contains just the scoped hash. A crash between these steps replays against domain idempotence.
        File(dir, file.nameWithoutExtension + ".seen").createNewFile()
        file.delete()
        val seen = dir.listFiles { entry -> entry.extension == "seen" }.orEmpty()
        if (seen.size > MAX_SEEN_PER_SOURCE) seen.sortedBy { it.lastModified() }.take(seen.size - MAX_SEEN_PER_SOURCE).forEach { it.delete() }
    }

    fun clearSource(pkg: String, keepBinding: String?) {
        val subdir = hashFields(pkg)
        val keep = keepBinding?.let { hashFields(it) }
        root.listFiles()?.forEach { dataset ->
            File(dataset, subdir).listFiles()?.filter { it.name != keep }?.forEach(File::deleteRecursively)
        }
    }

    fun clearDataset(dataset: String) { File(root, hashFields(dataset)).deleteRecursively() }
    fun clearOtherDatasets(dataset: String) {
        val keep = hashFields(dataset)
        root.listFiles()?.filter { it.name != keep }?.forEach(File::deleteRecursively)
    }
    companion object { private const val MAX_PENDING = 256; private const val MAX_SEEN_PER_SOURCE = 512 }
}
