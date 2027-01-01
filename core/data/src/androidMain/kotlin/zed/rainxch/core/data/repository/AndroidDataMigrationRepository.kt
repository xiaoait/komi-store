package zed.rainxch.core.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.DataMigrationRepository
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.system.exitProcess

class DataMigrationException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

@Serializable
private data class MigrationHostToken(
    val host: String,
    val token: String,
    val displayName: String? = null,
)

@Serializable
private data class MigrationTokens(
    val hostTokens: List<MigrationHostToken> = emptyList(),
    val githubToken: GithubDeviceTokenSuccessDto? = null,
)

@Serializable
private data class MigrationSettings(
    val tweaks: Map<String, JsonElement> = emptyMap(),
    val proxy: Map<String, JsonElement> = emptyMap(),
    val mirror: Map<String, JsonElement> = emptyMap(),
)

// The database and preference files transplant as raw files; both installs
// run the same schema, so no conversion is needed. Tokens and settings live
// in the keystore-backed secure store, which is bound to one install and
// cannot transplant, so they travel as plain JSON inside the archive
// instead.
class AndroidDataMigrationRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val hostTokenRepository: HostTokenRepository,
    private val tokenStore: TokenStore,
    private val tweaksRepository: TweaksRepository,
    private val proxyRepository: ProxyRepository,
    private val mirrorRepository: MirrorRepository,
    private val logger: KomiStoreLogger,
) : DataMigrationRepository {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun exportTo(targetDocument: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val entries = linkedMapOf<String, ByteArray>()

                checkpointDatabase()
                val dbFile = context.getDatabasePath(DB_FILE_NAME)
                if (!dbFile.exists()) {
                    throw DataMigrationException("Database file is missing")
                }
                entries[DB_FILE_NAME] = dbFile.readBytes()

                for (name in PREFERENCE_FILE_NAMES) {
                    val file = File(context.filesDir, name)
                    if (file.exists()) {
                        entries[name] = file.readBytes()
                    }
                }

                val tokens =
                    MigrationTokens(
                        hostTokens =
                            hostTokenRepository
                                .observeAll()
                                .first()
                                .map { MigrationHostToken(it.host, it.token, it.displayName) },
                        githubToken = tokenStore.tokenFlow().first(),
                    )
                entries[TOKENS_FILE_NAME] =
                    json.encodeToString(MigrationTokens.serializer(), tokens).encodeToByteArray()

                val settings =
                    MigrationSettings(
                        tweaks = tweaksRepository.exportSettings(),
                        proxy = proxyRepository.exportSettings(),
                        mirror = mirrorRepository.exportSettings(),
                    )
                entries[SETTINGS_FILE_NAME] =
                    json.encodeToString(MigrationSettings.serializer(), settings).encodeToByteArray()

                val uri = Uri.parse(targetDocument)
                val output =
                    context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw DataMigrationException("Cannot open the export target")
                output.use { stream ->
                    ZipOutputStream(stream).use { zip ->
                        for ((name, bytes) in entries) {
                            zip.putNextEntry(ZipEntry(name))
                            zip.write(bytes)
                            zip.closeEntry()
                        }
                    }
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Migration export failed: ${e.message}")
                Result.failure(DataMigrationException("Export failed", e))
            }
        }

    override suspend fun importFrom(sourceDocument: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val entries = readArchive(Uri.parse(sourceDocument))

                val dbBytes =
                    entries[DB_FILE_NAME]
                        ?: throw DataMigrationException("Archive has no database")
                val tokens =
                    entries[TOKENS_FILE_NAME]?.let { bytes ->
                        json.decodeFromString(MigrationTokens.serializer(), bytes.decodeToString())
                    }
                // Archives from older versions carry no settings; those
                // imports proceed exactly as before.
                val settings =
                    entries[SETTINGS_FILE_NAME]?.let { bytes ->
                        val parsed =
                            json.decodeFromString(
                                MigrationSettings.serializer(),
                                bytes.decodeToString(),
                            )
                        val sections =
                            listOf(parsed.tweaks, parsed.proxy, parsed.mirror)
                        if (sections.any { section -> section.values.any { it is JsonObject } }) {
                            throw DataMigrationException("Archive settings are malformed")
                        }
                        parsed
                    }

                // Everything is validated before anything is overwritten.
                if (tokens != null) {
                    for (hostToken in tokens.hostTokens) {
                        hostTokenRepository.set(
                            host = hostToken.host,
                            token = hostToken.token,
                            displayName = hostToken.displayName,
                        )
                    }
                    tokens.githubToken?.let { tokenStore.save(it) }
                }

                if (settings != null) {
                    tweaksRepository.importSettings(settings.tweaks)
                    proxyRepository.importSettings(settings.proxy)
                    mirrorRepository.importSettings(settings.mirror)
                }

                database.close()
                val dbFile = context.getDatabasePath(DB_FILE_NAME)
                dbFile.parentFile?.mkdirs()
                dbFile.writeBytes(dbBytes)
                for (suffix in listOf("-wal", "-shm", "-journal")) {
                    File(dbFile.path + suffix).delete()
                }

                for (name in PREFERENCE_FILE_NAMES) {
                    val bytes = entries[name] ?: continue
                    File(context.filesDir, name).writeBytes(bytes)
                }

                restartProcess()
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Migration import failed: ${e.message}")
                Result.failure(DataMigrationException("Import failed", e))
            }
        }

    private fun readArchive(uri: Uri): Map<String, ByteArray> {
        val input =
            context.contentResolver.openInputStream(uri)
                ?: throw DataMigrationException("Cannot open the import source")
        val entries = mutableMapOf<String, ByteArray>()
        input.use { stream ->
            ZipInputStream(stream).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        entries[entry.name] = zip.readBytes()
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        if (entries.isEmpty()) {
            throw DataMigrationException("Archive is empty or not a zip file")
        }
        return entries
    }

    private fun checkpointDatabase() {
        runCatching {
            database.openHelper.writableDatabase
                .query("PRAGMA wal_checkpoint(TRUNCATE)")
                .use { it.moveToFirst() }
        }.onFailure { logger.warn("WAL checkpoint failed: ${it.message}") }
    }

    private fun restartProcess() {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val component = launchIntent?.component
        if (component != null) {
            val restartIntent = Intent.makeRestartActivityTask(component)
            context.startActivity(restartIntent)
        }
        exitProcess(0)
    }

    private companion object {
        const val DB_FILE_NAME = "github_store.db"
        const val TOKENS_FILE_NAME = "tokens.json"
        const val SETTINGS_FILE_NAME = "settings.json"
        val PREFERENCE_FILE_NAMES =
            listOf(
                "github_store.preferences_pb",
                "github_store_announcements.preferences_pb",
            )
    }
}
