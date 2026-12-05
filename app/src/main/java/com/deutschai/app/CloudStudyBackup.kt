package com.deutschai.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val CLOUD_SYNC_PREFERENCES = "deutschai_cloud_sync"
private const val CLOUD_SYNC_STATUS = "status"
private const val CLOUD_SYNC_MESSAGE = "message"
private const val CLOUD_SYNC_REMOTE_GENERATION = "remote_generation"
private const val CLOUD_SYNC_WORK_NAME = "deutschai-cloud-study-backup"
private const val CLOUD_SYNC_ACTION = "action"
private const val CLOUD_SYNC_EXPECTED_GENERATION = "expected_generation"
private const val CLOUD_SYNC_ACTION_AUTO = "auto"
private const val CLOUD_SYNC_ACTION_UPLOAD = "upload"
private const val CLOUD_SYNC_ACTION_RESTORE = "restore"
private const val CLOUD_BACKUP_CHUNK_BYTES = 256 * 1024
private const val CLOUD_BACKUP_MAX_CHUNKS = 24
private const val CLOUD_BACKUP_APP_ID = "com.deutschai.app"
private const val CLOUD_SNAPSHOT_SCHEMA = 1

internal fun splitCloudBackupPayload(bytes: ByteArray, chunkSize: Int = CLOUD_BACKUP_CHUNK_BYTES): List<ByteArray> {
    require(chunkSize > 0) { "Velikost části musí být kladná." }
    if (bytes.isEmpty()) return emptyList()
    val chunks = ArrayList<ByteArray>((bytes.size + chunkSize - 1) / chunkSize)
    var offset = 0
    while (offset < bytes.size) {
        val end = minOf(offset + chunkSize, bytes.size)
        chunks += bytes.copyOfRange(offset, end)
        offset = end
    }
    return chunks
}

internal fun cloudBackupSha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

private data class CloudBackupMetadata(
    val generation: String,
    val contentHash: String,
    val chunksCount: Int,
    val contentBytes: Long
)

private data class DownloadedCloudBackup(
    val metadata: CloudBackupMetadata,
    val json: String
)

private data class PreviousCloudBackup(
    val generation: String?,
    val chunksCount: Int
)

private class CloudBackupGenerationChangedException :
    IllegalStateException("Cloudová záloha se mezitím změnila. Načítám její aktuální stav.")

private suspend fun <T> Task<T>.awaitCloudResult(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (task.isSuccessful) {
                continuation.resume(task.result)
            } else {
                continuation.resumeWithException(
                    task.exception ?: IllegalStateException("Požadavek na cloudové úložiště selhal.")
                )
            }
        }
    }

internal object CloudStudyBackup {
    fun isConfigured(context: Context): Boolean =
        runCatching { FirebaseApp.initializeApp(context.applicationContext) != null }.getOrDefault(false)

    fun currentUser(context: Context): FirebaseUser? {
        if (!isConfigured(context)) return null
        return runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
    }

    suspend fun signIn(activity: Activity): FirebaseUser {
        check(isConfigured(activity)) {
            "Cloudová záloha zatím není propojena s Firebase projektem."
        }

        val clientIdResource = activity.resources.getIdentifier(
            "default_web_client_id",
            "string",
            activity.packageName
        )
        check(clientIdResource != 0) {
            "V konfiguraci Google chybí OAuth klient. Zkontroluj nastavení Google přihlášení ve Firebase."
        }
        val serverClientId = activity.getString(clientIdResource)

        val googleIdOption = GetGoogleIdOption.Builder()
            .setServerClientId(serverClientId)
            .setFilterByAuthorizedAccounts(false)
            .setAutoSelectEnabled(false)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        val response = CredentialManager.create(activity).getCredential(activity, request)
        val credential = response.credential as? CustomCredential
            ?: throw IllegalStateException("Google nevrátil očekávaný přihlašovací údaj.")
        check(credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            "Vybraný přihlašovací údaj není podporovaný Google účet."
        }

        val googleToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
        val firebaseCredential = GoogleAuthProvider.getCredential(googleToken, null)
        return FirebaseAuth.getInstance()
            .signInWithCredential(firebaseCredential)
            .awaitCloudResult()
            .user
            ?: throw IllegalStateException("Přihlášení proběhlo bez uživatelského účtu.")
    }

    fun signOut(context: Context) {
        if (isConfigured(context)) {
            FirebaseAuth.getInstance().signOut()
        }
        syncPreferences(context).edit()
            .putString(CLOUD_SYNC_STATUS, "SIGNED_OUT")
            .putString(CLOUD_SYNC_MESSAGE, "Odhlášeno. Studijní data zůstávají bezpečně uložená v telefonu i v cloudu.")
            .remove(CLOUD_SYNC_REMOTE_GENERATION)
            .apply()
    }

    private fun firestore(): FirebaseFirestore = FirebaseFirestore.getInstance()

    private fun userDocument(userId: String) =
        firestore().collection("users").document(userId)

    private fun metadataDocument(userId: String) =
        userDocument(userId).collection("backup").document("current")

    private fun chunkDocument(userId: String, generation: String, index: Int) =
        userDocument(userId).collection("backup_chunks").document("${generation}-$index")

    private fun syncPreferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(CLOUD_SYNC_PREFERENCES, Context.MODE_PRIVATE)

    private fun generationKey(userId: String) = "last_generation_$userId"
    private fun hashKey(userId: String) = "last_hash_$userId"

    private fun setStatus(
        context: Context,
        status: String,
        message: String? = null,
        remoteGeneration: String? = null
    ) {
        val editor = syncPreferences(context).edit().putString(CLOUD_SYNC_STATUS, status)
        if (message.isNullOrBlank()) {
            editor.remove(CLOUD_SYNC_MESSAGE)
        } else {
            editor.putString(CLOUD_SYNC_MESSAGE, message)
        }
        if (remoteGeneration == null) {
            editor.remove(CLOUD_SYNC_REMOTE_GENERATION)
        } else {
            editor.putString(CLOUD_SYNC_REMOTE_GENERATION, remoteGeneration)
        }
        editor.apply()
    }

    private fun recordSynced(context: Context, userId: String, metadata: CloudBackupMetadata) {
        syncPreferences(context).edit()
            .putString(generationKey(userId), metadata.generation)
            .putString(hashKey(userId), metadata.contentHash)
            .putLong("last_sync_ms", System.currentTimeMillis())
            .putString(CLOUD_SYNC_STATUS, "SYNCED")
            .putString(CLOUD_SYNC_MESSAGE, "Pokrok je synchronizovaný.")
            .remove(CLOUD_SYNC_REMOTE_GENERATION)
            .apply()
    }

    private fun metadataFrom(snapshot: DocumentSnapshot): CloudBackupMetadata {
        val generation = snapshot.getString("generation")
            ?: throw IllegalStateException("Cloudová záloha nemá platné označení verze.")
        val contentHash = snapshot.getString("contentHash")
            ?: throw IllegalStateException("Cloudová záloha neobsahuje kontrolní součet.")
        val chunksCount = snapshot.getLong("chunksCount")?.toInt()
            ?: throw IllegalStateException("Cloudová záloha nemá platný počet částí.")
        val contentBytes = snapshot.getLong("contentBytes")
            ?: throw IllegalStateException("Cloudová záloha nemá platnou velikost.")
        val schema = snapshot.getLong("schemaVersion")?.toInt()
        require(snapshot.getString("appId") == CLOUD_BACKUP_APP_ID && schema == CLOUD_SNAPSHOT_SCHEMA) {
            "Cloudová záloha nepatří této verzi aplikace."
        }
        require(chunksCount in 1..CLOUD_BACKUP_MAX_CHUNKS) {
            "Cloudová záloha obsahuje nepovolený počet částí."
        }
        require(contentBytes in 1..STUDY_BACKUP_MAX_BYTES.toLong()) {
            "Cloudová záloha má nepovolenou velikost."
        }
        require(contentHash.matches(Regex("[a-f0-9]{64}"))) {
            "Cloudová záloha obsahuje neplatný kontrolní součet."
        }
        return CloudBackupMetadata(generation, contentHash, chunksCount, contentBytes)
    }

    private suspend fun readMetadata(userId: String): CloudBackupMetadata? {
        val snapshot = metadataDocument(userId).get().awaitCloudResult()
        if (!snapshot.exists()) return null
        return metadataFrom(snapshot)
    }

    private suspend fun download(userId: String): DownloadedCloudBackup {
        val metadata = readMetadata(userId)
            ?: throw IllegalStateException("V cloudu zatím není uložená žádná záloha.")
        val output = ByteArrayOutputStream(metadata.contentBytes.toInt())
        repeat(metadata.chunksCount) { index ->
            val snapshot = chunkDocument(userId, metadata.generation, index)
                .get()
                .awaitCloudResult()
            val encoded = snapshot.getString("payload")
                ?: throw IllegalStateException("Část ${index + 1} cloudové zálohy chybí.")
            val chunk = Base64.decode(encoded, Base64.DEFAULT)
            require(output.size() + chunk.size <= STUDY_BACKUP_MAX_BYTES) {
                "Stažená cloudová záloha překračuje povolenou velikost."
            }
            output.write(chunk)
        }

        val bytes = output.toByteArray()
        require(bytes.size.toLong() == metadata.contentBytes) {
            "Stažená cloudová záloha nemá očekávanou velikost."
        }
        require(cloudBackupSha256(bytes) == metadata.contentHash) {
            "Kontrolní součet cloudové zálohy nesouhlasí. Data nebyla obnovena."
        }

        val json = String(bytes, Charsets.UTF_8)
        StudyDataBackup.parse(json)
        return DownloadedCloudBackup(metadata, json)
    }

    private suspend fun upload(
        userId: String,
        json: String,
        expectedGeneration: String?
    ): CloudBackupMetadata {
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..STUDY_BACKUP_MAX_BYTES) {
            "Studijní data překračují maximální velikost cloudové zálohy."
        }
        val chunks = splitCloudBackupPayload(bytes)
        require(chunks.size in 1..CLOUD_BACKUP_MAX_CHUNKS) {
            "Cloudovou zálohu se nepodařilo rozdělit na podporovaný počet částí."
        }

        val generation = UUID.randomUUID().toString()
        val contentHash = cloudBackupSha256(bytes)
        val metadataRef = metadataDocument(userId)
        val newChunkDocuments = chunks.mapIndexed { index, chunk ->
            chunkDocument(userId, generation, index) to Base64.encodeToString(chunk, Base64.NO_WRAP)
        }

        val previousChunks = firestore().runTransaction { transaction ->
            val previous = transaction.get(metadataRef)
            val actualGeneration = if (previous.exists()) {
                previous.getString("generation")
                    ?: throw IllegalStateException("Cloudová metadata jsou poškozená; bezpečný zápis byl zastaven.")
            } else {
                null
            }
            if (actualGeneration != expectedGeneration) {
                throw CloudBackupGenerationChangedException()
            }

            val previousChunkCount = previous.getLong("chunksCount")?.toInt() ?: 0
            newChunkDocuments.forEach { (reference, payload) ->
                transaction.set(
                    reference,
                    mapOf(
                        "payload" to payload,
                        "schemaVersion" to CLOUD_SNAPSHOT_SCHEMA
                    )
                )
            }

            transaction.set(
                metadataRef,
                mapOf(
                    "appId" to CLOUD_BACKUP_APP_ID,
                    "schemaVersion" to CLOUD_SNAPSHOT_SCHEMA,
                    "generation" to generation,
                    "contentHash" to contentHash,
                    "chunksCount" to chunks.size,
                    "contentBytes" to bytes.size.toLong(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            PreviousCloudBackup(actualGeneration, previousChunkCount)
        }.awaitCloudResult()

        // Remove the previous generation after the new metadata is committed. A
        // cleanup failure can leave harmless orphan chunks, but cannot undo the
        // newly committed snapshot or push a large delete into the upload transaction.
        previousChunks.generation?.let { previousGeneration ->
            if (previousGeneration != generation) {
                val cleanup = firestore().batch()
                repeat(previousChunks.chunksCount.coerceIn(0, CLOUD_BACKUP_MAX_CHUNKS)) { index ->
                    cleanup.delete(chunkDocument(userId, previousGeneration, index))
                }
                runCatching { cleanup.commit().awaitCloudResult() }
            }
        }

        return CloudBackupMetadata(
            generation = generation,
            contentHash = contentHash,
            chunksCount = chunks.size,
            contentBytes = bytes.size.toLong()
        )
    }

    suspend fun runAutomaticSync(context: Context, userId: String) {
        val localJson = StudyDataBackup.exportForCloud(context)
        val localPayload = StudyDataBackup.parse(localJson)
        val localBytes = localJson.toByteArray(Charsets.UTF_8)
        val localHash = cloudBackupSha256(localBytes)
        val remote = readMetadata(userId)

        if (remote == null) {
            val uploaded = upload(userId, localJson, expectedGeneration = null)
            recordSynced(context, userId, uploaded)
            return
        }

        // A newly installed app has no learning history to protect. Restore an
        // existing cloud snapshot automatically instead of asking the user to
        // choose between real progress and an empty set of local preferences.
        if (localPayload.storedValueCount == 0) {
            restoreCurrentCloud(context, userId, remote.generation)
            return
        }

        if (remote.contentHash == localHash) {
            recordSynced(context, userId, remote)
            return
        }

        val preferences = syncPreferences(context)
        val lastGeneration = preferences.getString(generationKey(userId), null)
        val lastHash = preferences.getString(hashKey(userId), null)

        when {
            lastGeneration == remote.generation || lastHash == remote.contentHash -> {
                val uploaded = upload(userId, localJson, expectedGeneration = remote.generation)
                recordSynced(context, userId, uploaded)
            }
            else -> {
                setStatus(
                    context,
                    status = "CONFLICT",
                    message = "V telefonu a v cloudu jsou rozdílné studijní pokroky. Vyber, kterou verzi zachovat.",
                    remoteGeneration = remote.generation
                )
            }
        }
    }

    suspend fun uploadCurrentDevice(context: Context, userId: String, expectedGeneration: String) {
        val json = StudyDataBackup.exportForCloud(context)
        val uploaded = upload(userId, json, expectedGeneration)
        recordSynced(context, userId, uploaded)
    }

    suspend fun restoreCurrentCloud(context: Context, userId: String, expectedGeneration: String) {
        val downloaded = download(userId)
        if (downloaded.metadata.generation != expectedGeneration) {
            throw CloudBackupGenerationChangedException()
        }
        val payload = StudyDataBackup.parse(downloaded.json)
        CloudSyncScheduler.runWithoutScheduling {
            StudyDataBackup.restore(context, payload)
        }
        recordSynced(context, userId, downloaded.metadata)
    }

    suspend fun refreshConflictState(context: Context, userId: String) {
        val metadata = readMetadata(userId)
        if (metadata == null) {
            setStatus(context, "IDLE", "V cloudu zatím není záloha. Při další synchronizaci se nahraje tento telefon.")
        } else {
            setStatus(
                context,
                "CONFLICT",
                "V telefonu a v cloudu jsou rozdílné studijní pokroky. Vyber, kterou verzi zachovat.",
                metadata.generation
            )
        }
    }

    fun markPending(context: Context, message: String = "Záloha čeká na Wi‑Fi nebo jiné neúčtované připojení.") {
        setStatus(context, "PENDING", message)
    }

    fun markError(context: Context, message: String) {
        setStatus(context, "ERROR", message)
    }

    suspend fun updateConflictAfterGenerationChange(context: Context, userId: String) {
        refreshConflictState(context, userId)
    }
}

internal object CloudSyncScheduler {
    private val registeredListeners = mutableListOf<Pair<SharedPreferences, SharedPreferences.OnSharedPreferenceChangeListener>>()

    @Volatile
    private var restoringCloudSnapshot = false

    @Synchronized
    fun register(context: Context) {
        if (registeredListeners.isNotEmpty()) return
        val appContext = context.applicationContext
        studyBackupPreferenceNames.forEach { name ->
            val preferences = appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                if (!restoringCloudSnapshot && CloudStudyBackup.currentUser(appContext) != null) {
                    enqueueAutomaticSync(appContext)
                }
            }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            registeredListeners += preferences to listener
        }
    }

    fun runWithoutScheduling(block: () -> Unit) {
        restoringCloudSnapshot = true
        try {
            block()
        } finally {
            restoringCloudSnapshot = false
        }
    }

    fun enqueueAutomaticSync(context: Context) {
        if (CloudStudyBackup.currentUser(context) == null) return
        enqueue(context, CLOUD_SYNC_ACTION_AUTO, expectedGeneration = null)
    }

    fun enqueueUpload(context: Context, expectedGeneration: String) {
        enqueue(context, CLOUD_SYNC_ACTION_UPLOAD, expectedGeneration)
    }

    fun enqueueRestore(context: Context, expectedGeneration: String) {
        enqueue(context, CLOUD_SYNC_ACTION_RESTORE, expectedGeneration)
    }

    private fun enqueue(context: Context, action: String, expectedGeneration: String?) {
        val user = CloudStudyBackup.currentUser(context) ?: return
        val data = workDataOf(
            CLOUD_SYNC_ACTION to action,
            CLOUD_SYNC_EXPECTED_GENERATION to expectedGeneration,
            "user_id" to user.uid
        )
        val request = OneTimeWorkRequestBuilder<CloudStudyBackupWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .build()
            )
            .setInputData(data)
            .setInitialDelay(if (action == CLOUD_SYNC_ACTION_AUTO) 12 else 0, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        CloudStudyBackup.markPending(context)
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            CLOUD_SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}

class CloudStudyBackupWorker(
    appContext: Context,
    workerParameters: WorkerParameters
) : CoroutineWorker(appContext, workerParameters) {

    override suspend fun doWork(): Result {
        if (!CloudStudyBackup.isConfigured(applicationContext)) return Result.success()
        val user = CloudStudyBackup.currentUser(applicationContext) ?: return Result.success()
        val expectedUserId = inputData.getString("user_id")
        if (expectedUserId != null && expectedUserId != user.uid) return Result.success()

        return try {
            when (inputData.getString(CLOUD_SYNC_ACTION) ?: CLOUD_SYNC_ACTION_AUTO) {
                CLOUD_SYNC_ACTION_UPLOAD -> {
                    val generation = inputData.getString(CLOUD_SYNC_EXPECTED_GENERATION)
                        ?: throw IllegalArgumentException("Chybí očekávaná cloudová verze.")
                    CloudStudyBackup.uploadCurrentDevice(applicationContext, user.uid, generation)
                }
                CLOUD_SYNC_ACTION_RESTORE -> {
                    val generation = inputData.getString(CLOUD_SYNC_EXPECTED_GENERATION)
                        ?: throw IllegalArgumentException("Chybí očekávaná cloudová verze.")
                    CloudStudyBackup.restoreCurrentCloud(applicationContext, user.uid, generation)
                }
                else -> CloudStudyBackup.runAutomaticSync(applicationContext, user.uid)
            }
            Result.success()
        } catch (_: CloudBackupGenerationChangedException) {
            runCatching { CloudStudyBackup.updateConflictAfterGenerationChange(applicationContext, user.uid) }
            Result.success()
        } catch (failure: Exception) {
            CloudStudyBackup.markError(
                applicationContext,
                failure.localizedMessage ?: "Automatická synchronizace se nepodařila."
            )
            Result.retry()
        }
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

@Composable
internal fun CloudStudyBackupScreen(
    onBack: () -> Unit,
    onHome: () -> Unit,
    onEmergencyBackup: () -> Unit,
    onRestored: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    val syncPreferences = remember(context) {
        context.getSharedPreferences(CLOUD_SYNC_PREFERENCES, Context.MODE_PRIVATE)
    }

    var userEmail by remember(context) {
        mutableStateOf(CloudStudyBackup.currentUser(context)?.email)
    }
    var syncStatus by remember(syncPreferences) {
        mutableStateOf(syncPreferences.getString(CLOUD_SYNC_STATUS, "IDLE") ?: "IDLE")
    }
    var syncMessage by remember(syncPreferences) {
        mutableStateOf(syncPreferences.getString(CLOUD_SYNC_MESSAGE, null))
    }
    var remoteGeneration by remember(syncPreferences) {
        mutableStateOf(syncPreferences.getString(CLOUD_SYNC_REMOTE_GENERATION, null))
    }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var showConflict by remember { mutableStateOf(false) }

    val firebaseConfigured = remember(context) { CloudStudyBackup.isConfigured(context) }

    DisposableEffect(syncPreferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
            if (
                key == null ||
                key == CLOUD_SYNC_STATUS ||
                key == CLOUD_SYNC_MESSAGE ||
                key == CLOUD_SYNC_REMOTE_GENERATION
            ) {
                syncStatus = preferences.getString(CLOUD_SYNC_STATUS, "IDLE") ?: "IDLE"
                syncMessage = preferences.getString(CLOUD_SYNC_MESSAGE, null)
                remoteGeneration = preferences.getString(CLOUD_SYNC_REMOTE_GENERATION, null)
            }
        }
        syncPreferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { syncPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    LaunchedEffect(syncStatus) {
        if (syncStatus == "CONFLICT" && !remoteGeneration.isNullOrBlank()) {
            showConflict = true
        }
        if (syncStatus == "SYNCED") {
            userEmail = CloudStudyBackup.currentUser(context)?.email
            onRestored()
        }
    }

    if (showConflict && !remoteGeneration.isNullOrBlank()) {
        val generation = remoteGeneration!!
        AlertDialog(
            onDismissRequest = { showConflict = false },
            title = { Text("Našli jsme dva různé pokroky") },
            text = {
                Text(
                    "Tento telefon a Google účet obsahují odlišná studijní data. " +
                        "Vyber jednu verzi. Druhá verze bude nahrazena, proto se rozhodni podle toho, " +
                        "kde je tvůj aktuálnější pokrok."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showConflict = false
                        CloudSyncScheduler.enqueueUpload(context, generation)
                    }
                ) { Text("Nahrát pokrok z telefonu") }
            },
            dismissButton = {
                Row {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            showConflict = false
                            CloudSyncScheduler.enqueueRestore(context, generation)
                        }
                    ) { Text("Obnovit z cloudu") }
                    TextButton(onClick = { showConflict = false }) { Text("Později") }
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        AppScreenHeader(title = "Záloha v cloudu", onBack = onBack, onHome = onHome)

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = CardSurface)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Jeden účet, všechna tvoje zařízení",
                    color = Ink,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Přihlas se Google účtem. Výsledky kurzů, slovníčky, denní cíle a opakování se pak budou automaticky zálohovat.",
                    color = Muted,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
                Text(
                    "Synchronizace probíhá pouze přes Wi‑Fi nebo jiné neúčtované připojení. Bez přihlášení aplikace dál funguje a ukládá pokrok v telefonu.",
                    color = Muted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = CardSurface)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Google účet", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                when {
                    !firebaseConfigured -> {
                        Text(
                            "Přihlášení bude dostupné po propojení aplikace s jejím Firebase projektem. Do té doby zůstává pokrok pouze v tomto telefonu.",
                            color = Muted,
                            fontSize = 13.sp,
                            lineHeight = 19.sp
                        )
                    }
                    !userEmail.isNullOrBlank() -> {
                        Text(userEmail.orEmpty(), color = ForestText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        OutlinedButton(
                            onClick = {
                                CloudStudyBackup.signOut(context)
                                userEmail = null
                                feedback = "Odhlášení proběhlo. Lokální pokrok zůstal zachován."
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy
                        ) { Text("Odhlásit Google účet") }
                    }
                    else -> {
                        Text(
                            "Účet je dobrovolný. Aplikace nebude číst tvoje e-maily ani jiné soubory na Disku.",
                            color = Muted,
                            fontSize = 13.sp,
                            lineHeight = 19.sp
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    busy = true
                                    feedback = null
                                    try {
                                        val signedIn = CloudStudyBackup.signIn(
                                            activity ?: throw IllegalStateException("Nepodařilo se otevřít přihlášení Google.")
                                        )
                                        userEmail = signedIn.email
                                        CloudSyncScheduler.enqueueAutomaticSync(context)
                                        feedback = "Google účet je propojen. Zjišťuji stav cloudové zálohy."
                                    } catch (failure: Exception) {
                                        feedback = failure.localizedMessage ?: "Přihlášení se nepodařilo."
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy
                        ) { Text(if (busy) "Přihlašuji…" else "Přihlásit se přes Google") }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = CardSurface)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text("Stav zálohy", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                val statusTitle = when (syncStatus) {
                    "SYNCED" -> "Synchronizováno"
                    "PENDING" -> "Čeká na Wi‑Fi"
                    "CONFLICT" -> "Vyžaduje tvoje rozhodnutí"
                    "ERROR" -> "Synchronizace se nepodařila"
                    "SIGNED_OUT" -> "Google účet je odhlášen"
                    else -> "Zatím bez cloudové zálohy"
                }
                Text(statusTitle, color = if (syncStatus == "ERROR") MaterialTheme.colorScheme.error else ForestText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    syncMessage ?: "Po přihlášení se pokrok automaticky nahraje. Další změny se synchronizují na neúčtovaném připojení.",
                    color = Muted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
                if (!userEmail.isNullOrBlank()) {
                    Button(
                        onClick = { CloudSyncScheduler.enqueueAutomaticSync(context) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy && syncStatus != "CONFLICT"
                    ) { Text("Zkontrolovat a synchronizovat") }
                }
                if (syncStatus == "CONFLICT" && !remoteGeneration.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = { showConflict = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Vybrat verzi pokroku") }
                }
            }
        }

        if (!feedback.isNullOrBlank()) {
            Text(feedback.orEmpty(), color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
        }

        Spacer(Modifier.height(2.dp))
        OutlinedButton(
            onClick = onEmergencyBackup,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Nouzová záloha do souboru") }
        Text(
            "Souborová záloha zůstává jen jako nouzová možnost. Pro běžné používání stačí Google účet a automatická synchronizace.",
            color = Muted,
            fontSize = 11.sp,
            lineHeight = 16.sp
        )
        Spacer(Modifier.height(12.dp))
    }
}
