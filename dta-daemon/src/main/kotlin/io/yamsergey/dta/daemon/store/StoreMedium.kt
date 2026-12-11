package io.yamsergey.dta.daemon.store

import java.io.File
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Feature 076: where a [HostStore] lives. History on disk ([DiskMedium], `<home>/store/`) is plain
 * and outlives the daemon. The session store ([SessionMedium], `<home>/session/`) has the same
 * schema, encrypted with a key that only this process holds, so nothing in its files can be read
 * once the process is gone. Nothing else in the store knows which one it has.
 */
sealed interface StoreMedium {
    /** The folder the store keeps its files in. */
    val root: File

    /** Opens a connection to the database [file] of this medium. */
    fun connect(file: File): Connection

    /** [file] as another connection of this process names it in `ATTACH DATABASE`, key included for the session. */
    fun attachUri(file: File): String

    /** The bodies of this medium, by content. */
    fun bodyStore(remover: DirRemover = DirRemover()): BodyStore

    /** A body being copied in pieces, kept in [file] until it is whole. */
    fun partial(file: File): PartialBody
}

class DiskMedium(override val root: File) : StoreMedium {
    override fun connect(file: File): Connection = DriverManager.getConnection("jdbc:sqlite:${file.path}")

    override fun attachUri(file: File): String = file.path

    override fun bodyStore(remover: DirRemover): BodyStore = FileBodyStore(File(root, "bodies"), remover)

    override fun partial(file: File): PartialBody = FilePartialBody(file)

    override fun toString() = "DiskMedium($root)"
}

/** The session store's medium: databases encrypted (aegis) with [key], given in the connection URL. */
class SessionMedium(override val root: File, private val key: SessionKey) : StoreMedium {
    override fun connect(file: File): Connection = try {
        DriverManager.getConnection("jdbc:sqlite:file:${file.path}?cipher=aegis&key=x'${key.hexForUrl()}'")
    } catch (e: SQLException) {
        // The driver may name the URL in its message; the key is never in a message.
        throw SQLException(e.message.orEmpty().replace(key.hexForUrl(), "<key>"), e.sqlState, e.errorCode).also { it.stackTrace = e.stackTrace }
    }

    override fun attachUri(file: File): String = "file:${file.path}?cipher=aegis&key=x'${key.hexForUrl()}'"

    override fun bodyStore(remover: DirRemover): BodyStore = EncryptedBodyStore(File(root, "bodies"), key, remover)

    override fun partial(file: File): PartialBody = EncryptedPartialBody(file, key)

    override fun toString() = "SessionMedium($root)"
}

/**
 * The session key (076 FR-001, FR-010): 32 bytes from a secure random source, new for every DTA
 * run, held only in memory. It is never written, logged or put in a message; [toString] is redacted.
 */
class SessionKey private constructor(private val bytes: ByteArray) {
    /** The key as the 64 hex digits of the connection URL. Only the medium uses it. */
    internal fun hexForUrl(): String = bytes.joinToString("") { "%02x".format(it) }

    /** The key for body files: derived, so one key never serves two ciphers. */
    internal fun bodyKey(): SecretKey = SecretKeySpec(
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(bytes, "HmacSHA256")) }.doFinal("dta-session-body-v1".toByteArray()),
        "AES",
    )

    override fun toString() = "SessionKey(redacted)"

    companion object {
        fun generate(): SessionKey = SessionKey(ByteArray(32).also { SecureRandom().nextBytes(it) })
    }
}
