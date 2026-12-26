package io.yamsergey.dta.sidecar.link

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.Cell
import io.yamsergey.dta.protocol.data.CellType
import io.yamsergey.dta.protocol.data.DataWriteResult
import io.yamsergey.dta.protocol.data.DbColumn
import io.yamsergey.dta.protocol.data.DbObject
import io.yamsergey.dta.protocol.data.DbSchema
import io.yamsergey.dta.protocol.data.ExecResult
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.PreferencesCodec
import io.yamsergey.dta.protocol.data.PrefsContent
import io.yamsergey.dta.protocol.data.QueryPage
import io.yamsergey.dta.protocol.data.SqlStatements
import io.yamsergey.dta.protocol.data.StoreIds
import io.yamsergey.dta.protocol.data.StoreInfo
import io.yamsergey.dta.protocol.data.StoreKind
import io.yamsergey.dta.protocol.data.StoreList
import java.io.File

/** SharedPreferences XML read as typed entries (no XML library: the format is a few flat tags). */
object SharedPrefsXml {
    private val ENTRY = Regex("""<(string|int|long|float|boolean)\s+name="([^"]*)"(?:\s+value="([^"]*)")?\s*(?:/>|>([\s\S]*?)</\1>)""")
    private val SET = Regex("""<set\s+name="([^"]*)"\s*(?:/>|>([\s\S]*?)</set>)""")
    private val ITEM = Regex("""<string>([\s\S]*?)</string>""")

    /** EncryptedSharedPreferences keeps its two keysets in the file it encrypts. */
    fun isEncrypted(xml: String) = "__androidx_security_crypto_encrypted_prefs_" in xml

    private fun unreadable(app: String) = "encrypted: readable only while $app runs"

    /** A preferences file as it is listed from disk: an encrypted one has nothing to show without its app's keys. */
    fun store(name: String, path: String, size: Long, xml: String?, app: String, note: String): StoreInfo {
        val id = StoreIds.of(StoreKind.PREFS, name)
        if (xml != null && isEncrypted(xml)) return StoreInfo(id, StoreKind.PREFS, name, path, size, "encrypted", Access.UNREADABLE, unreadable(app))
        return StoreInfo(id, StoreKind.PREFS, name, path, size, "plain", Access.FILE, note, xml?.let { runCatching { parse(it).size }.getOrNull() })
    }

    /** The file's entries; an encrypted file is refused, its ciphertext is no value. */
    fun entries(xml: String, app: String): List<io.yamsergey.dta.protocol.data.PrefEntry> {
        check(!isEncrypted(xml)) { unreadable(app) }
        return parse(xml)
    }

    fun parse(xml: String): List<io.yamsergey.dta.protocol.data.PrefEntry> {
        val out = ArrayList<io.yamsergey.dta.protocol.data.PrefEntry>()
        val withoutSets = SET.replace(xml) { m ->
            val items = ITEM.findAll(m.groupValues[2]).map { unescape(it.groupValues[1]) }.toList()
            out += io.yamsergey.dta.protocol.data.PrefEntry(unescape(m.groupValues[1]), PrefType.STRING_SET, kotlinx.serialization.json.JsonArray(items.map(::JsonPrimitiveOf)))
            ""
        }
        ENTRY.findAll(withoutSets).forEach { m ->
            val (kind, name, attr, body) = m.destructured
            val type = when (kind) { "string" -> PrefType.STRING; "int" -> PrefType.INT; "long" -> PrefType.LONG; "float" -> PrefType.FLOAT; else -> PrefType.BOOLEAN }
            val text = if (kind == "string") unescape(body) else attr
            out += io.yamsergey.dta.protocol.data.PrefEntry(unescape(name), type, runCatching { type.parse(text) }.getOrElse { JsonPrimitiveOf(text) })
        }
        return out.sortedBy { it.key }
    }

    private fun JsonPrimitiveOf(s: String) = kotlinx.serialization.json.JsonPrimitive(s)

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

/**
 * The app's stores read from their files while it is not running (feature 081, FR-042): databases opened read-only,
 * SharedPreferences XML, Preferences DataStore files. Nothing is written; every change is refused with the reason.
 */
class FileDataApi(private val context: Context) : DataApi {
    override val recorded: Boolean get() = true

    private val dataDir get() = File(context.applicationInfo.dataDir)

    private val appLabel get() = context.applicationInfo.loadLabel(context.packageManager).toString()

    private fun databases(): List<File> = File(dataDir, "databases").listFiles { f -> f.isFile && !f.name.endsWith("-journal") && !f.name.endsWith("-wal") && !f.name.endsWith("-shm") && !f.name.startsWith(".") }.orEmpty().sortedBy { it.name }
    private fun prefsFiles(): List<File> = File(dataDir, "shared_prefs").listFiles { f -> f.isFile && f.name.endsWith(".xml") }.orEmpty().sortedBy { it.name }
    private fun dataStores(): List<File> = File(dataDir, "files/datastore").listFiles { f -> f.isFile && !f.name.endsWith(".tmp") }.orEmpty().sortedBy { it.name }

    private fun open(store: String): SQLiteDatabase {
        val (_, name) = StoreIds.parse(store)
        return SQLiteDatabase.openDatabase(File(File(dataDir, "databases"), name).path, null, SQLiteDatabase.OPEN_READONLY)
    }

    override fun list(): StoreList {
        val note = "read from the file; the app is not running"
        val db = databases().map { f ->
            val info = runCatching { open("db:${f.name}").use { d -> d.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c -> val names = generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList(); (if ("room_master_table" in names) "room" else "sqlite") to names.size } } }.getOrNull()
            StoreInfo(StoreIds.of(StoreKind.DATABASE, f.name), StoreKind.DATABASE, f.name, f.path, f.length(), info?.first ?: "sqlite", if (info != null) Access.FILE else Access.UNREADABLE,
                if (info != null) note else "this file cannot be opened without the app (encrypted or not a database)", info?.second)
        }
        val prefs = prefsFiles().map { f ->
            SharedPrefsXml.store(f.name.removeSuffix(".xml"), f.path, f.length(), runCatching { f.readText() }.getOrNull(), appLabel, note)
        }
        val stores = dataStores().map { f ->
            val preferences = f.name.endsWith(".preferences_pb")
            val keys = if (preferences) runCatching { PreferencesCodec.decode(f.readBytes()).size }.getOrNull() else null
            StoreInfo(StoreIds.of(StoreKind.DATASTORE, f.name), StoreKind.DATASTORE, f.name, f.path, f.length(), if (preferences) "preferences" else "proto", Access.FILE, note, keys)
        }
        return StoreList(db + prefs + stores)
    }

    override fun readPrefs(store: String): PrefsContent {
        val (kind, name) = StoreIds.parse(store)
        val entries = if (kind == StoreKind.DATASTORE) PreferencesCodec.decode(File(File(dataDir, "files/datastore"), name).readBytes())
        else SharedPrefsXml.entries(File(File(dataDir, "shared_prefs"), "$name.xml").readText(), appLabel)
        return PrefsContent(store, entries, Access.FILE, "read from the file; the app is not running")
    }

    private fun refuse(): Nothing = throw IllegalStateException("$appLabel isn't running: shown from its files, changes need the app running.")

    override fun setPref(store: String, key: String, value: String, type: PrefType): DataWriteResult = refuse()

    override fun exec(store: String, sql: String): ExecResult = refuse()

    override fun schema(store: String): DbSchema = open(store).use { db ->
        val objects = ArrayList<DbObject>()
        db.rawQuery("SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY name", null).use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0); val name = c.getString(1)
                if (type == "table") {
                    val columns = db.rawQuery("PRAGMA table_info(${SqlStatements.identifier(name)})", null).use { p ->
                        generateSequence { if (p.moveToNext()) DbColumn(p.getString(1), p.getString(2).orEmpty(), p.getInt(3) != 0, p.getString(4), p.getInt(5)) else null }.toList()
                    }
                    val rows = runCatching { db.rawQuery("SELECT COUNT(*) FROM ${SqlStatements.identifier(name)}", null).use { r -> r.moveToFirst(); r.getLong(0) } }.getOrNull()
                    objects += DbObject(name, type, c.getString(3), columns, rows)
                } else objects += DbObject(name, type, c.getString(3), table = c.getString(2))
            }
        }
        DbSchema(store, objects, db.version, objects.any { it.name == "room_master_table" }, Access.FILE, "read from the file; the app is not running")
    }

    override fun query(store: String, sql: String, offset: Int, limit: Int): QueryPage = open(store).use { db ->
        db.rawQuery(sql, null).use { c ->
            val columns = c.columnNames.toList()
            val rows = ArrayList<List<Cell>>()
            while (c.moveToNext()) rows += columns.indices.map { cell(c, it) }
            QueryPage(store, columns, rows, offset, null)
        }
    }

    private fun cell(c: Cursor, i: Int): Cell = when (c.getType(i)) {
        Cursor.FIELD_TYPE_NULL -> Cell.NULL
        Cursor.FIELD_TYPE_INTEGER -> Cell(CellType.INTEGER, c.getLong(i).toString())
        Cursor.FIELD_TYPE_FLOAT -> Cell(CellType.REAL, c.getDouble(i).toString())
        Cursor.FIELD_TYPE_BLOB -> c.getBlob(i).let { b -> Cell(CellType.BLOB, b.take(Cell.BLOB_PREFIX).joinToString("") { "%02x".format(it) }, b.size, b.size > Cell.BLOB_PREFIX) }
        else -> Cell(CellType.TEXT, c.getString(i))
    }
}
