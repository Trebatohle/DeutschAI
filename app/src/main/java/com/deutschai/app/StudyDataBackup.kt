package com.deutschai.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter

internal const val STUDY_BACKUP_SCHEMA_VERSION = 1
internal const val STUDY_BACKUP_MAX_BYTES = 5 * 1024 * 1024
private const val STUDY_BACKUP_APP_ID = "com.deutschai.app"
private const val PROGRESS_MIGRATION_KEY = "perfect_activity_results_migrated_v1"

internal val studyBackupPreferenceNames = linkedSetOf(
    "deutschai_progress",
    "deutschai_course_results",
    "deutschai_daily_study_plan",
    "deutschai_reward_points",
    "deutschai_placement_assessment",
    "deutschai_personal_vocabulary_v1",
    "deutschai_learning_activity",
    "deutschai_long_term_memory",
    "deutschai_study_habits",
    "deutschai_frequency_vocabulary_progress",
    "deutschai_smart_phrase_review",
    "deutschai_vocabulary_preferences_v1"
)

internal data class StudyDataBackupPayload(
    val createdAt: String,
    val preferences: Map<String, Map<String, Any>>
) {
    val storedValueCount: Int
        get() = preferences.values.sumOf { it.size }
}

internal fun isSupportedStudyBackupMetadata(appId: String, schemaVersion: Int): Boolean =
    appId == STUDY_BACKUP_APP_ID && schemaVersion == STUDY_BACKUP_SCHEMA_VERSION

internal fun hasCompleteStudyBackupPreferenceSet(names: Set<String>): Boolean =
    names == studyBackupPreferenceNames

internal object StudyDataBackup {
    fun export(context: Context): String =
        exportWithCreatedAt(context, Instant.now().toString())

    // A fixed timestamp keeps the cloud fingerprint stable when learning data has not changed.
    fun exportForCloud(context: Context): String =
        exportWithCreatedAt(context, "2000-01-01T00:00:00Z")

    private fun exportWithCreatedAt(context: Context, createdAt: String): String {
        val appContext = context.applicationContext
        val preferencesJson = JSONObject()

        studyBackupPreferenceNames.sorted().forEach { name ->
            val valuesJson = JSONObject()
            val values = appContext.getSharedPreferences(name, Context.MODE_PRIVATE).all
            values.toSortedMap().forEach { (key, value) ->
                // Keep the migration marker belonging to this installation. A clean
                // installation can safely rerun the migration after data is restored.
                if (name != "deutschai_progress" || key != PROGRESS_MIGRATION_KEY) {
                    val storedValue = value
                        ?: throw IllegalArgumentException("Studijní data obsahují prázdnou hodnotu.")
                    valuesJson.put(key, encodeValue(storedValue))
                }
            }
            preferencesJson.put(name, valuesJson)
        }

        val result = JSONObject()
            .put("appId", STUDY_BACKUP_APP_ID)
            .put("schemaVersion", STUDY_BACKUP_SCHEMA_VERSION)
            .put("createdAt", createdAt)
            .put("preferences", preferencesJson)
            .toString(2)

        require(result.toByteArray(Charsets.UTF_8).size <= STUDY_BACKUP_MAX_BYTES) {
            "Záloha je větší než povolených 5 MB."
        }
        return result
    }

    fun parse(raw: String): StudyDataBackupPayload {
        require(raw.toByteArray(Charsets.UTF_8).size <= STUDY_BACKUP_MAX_BYTES) {
            "Soubor zálohy je větší než povolených 5 MB."
        }
        val root = JSONObject(raw)
        val appId = root.optString("appId", "")
        val schemaVersion = root.optInt("schemaVersion", -1)
        require(isSupportedStudyBackupMetadata(appId, schemaVersion)) {
            "Tento soubor není podporovaná záloha aplikace Němčina na jistotu."
        }

        val createdAt = root.optString("createdAt", "")
        require(runCatching { Instant.parse(createdAt) }.isSuccess) {
            "Záloha neobsahuje platné datum vytvoření."
        }

        val preferencesJson = root.optJSONObject("preferences")
            ?: throw IllegalArgumentException("V záloze chybí studijní data.")
        val names = preferencesJson.keys().asSequence().toSet()
        require(hasCompleteStudyBackupPreferenceSet(names)) {
            "Záloha neobsahuje úplnou sadu studijních dat nebo obsahuje neznámé položky."
        }

        var totalEntries = 0
        val decoded = studyBackupPreferenceNames.associateWith { name ->
            val store = preferencesJson.optJSONObject(name)
                ?: throw IllegalArgumentException("Záloha úložiště $name je poškozená.")
            val values = linkedMapOf<String, Any>()
            val iterator = store.keys()
            while (iterator.hasNext()) {
                val key = iterator.next()
                require(key.isNotBlank() && key.length <= 512) {
                    "Záloha obsahuje neplatný klíč studijních dat."
                }
                totalEntries += 1
                require(totalEntries <= 20_000) {
                    "Záloha obsahuje příliš mnoho položek."
                }
                values[key] = decodeValue(
                    store.optJSONObject(key)
                        ?: throw IllegalArgumentException("Položka $key v záloze je poškozená.")
                )
            }
            values
        }

        return StudyDataBackupPayload(createdAt = createdAt, preferences = decoded)
    }

    fun restore(context: Context, payload: StudyDataBackupPayload) {
        require(hasCompleteStudyBackupPreferenceSet(payload.preferences.keys)) {
            "Záloha neobsahuje úplnou sadu studijních dat."
        }
        val appContext = context.applicationContext
        val stores = studyBackupPreferenceNames.associateWith { name ->
            appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        }
        val before = stores.mapValues { (_, prefs) -> copyValues(prefs.all) }

        try {
            studyBackupPreferenceNames.forEach { name ->
                val preferences = stores.getValue(name)
                val values = payload.preferences.getValue(name).toMutableMap()

                // Preserve this installation's migration state. If the destination
                // is a clean install, the next progress read will migrate legacy data.
                if (name == "deutschai_progress") {
                    before.getValue(name)[PROGRESS_MIGRATION_KEY]?.let {
                        values[PROGRESS_MIGRATION_KEY] = it
                    }
                }

                val editor = preferences.edit().clear()
                values.forEach { (key, value) -> putValue(editor, key, value) }
                check(editor.commit()) { "Nepodařilo se uložit úložiště $name." }
            }
        } catch (failure: Throwable) {
            before.forEach { (name, oldValues) ->
                runCatching {
                    val editor = stores.getValue(name).edit().clear()
                    oldValues.forEach { (key, value) -> putValue(editor, key, value) }
                    editor.commit()
                }
            }
            throw IllegalStateException(
                "Obnova se nepodařila. Aplikace se pokusila vrátit původní data.",
                failure
            )
        }
    }

    private fun encodeValue(value: Any): JSONObject = when (value) {
        is String -> JSONObject().put("type", "string").put("value", value)
        is Boolean -> JSONObject().put("type", "boolean").put("value", value)
        is Int -> JSONObject().put("type", "int").put("value", value)
        is Long -> JSONObject().put("type", "long").put("value", value.toString())
        is Float -> JSONObject().put("type", "float").put("value", value.toString())
        is Set<*> -> {
            val strings = value.map {
                it as? String ?: throw IllegalArgumentException("Záloha obsahuje nepodporovanou sadu hodnot.")
            }.sorted()
            JSONObject().put("type", "string_set").put("value", JSONArray(strings))
        }
        else -> throw IllegalArgumentException("Záloha obsahuje nepodporovaný typ studijních dat.")
    }

    private fun decodeValue(value: JSONObject): Any {
        val type = value.optString("type", "")
        val raw = value.opt("value")
        return when (type) {
            "string" -> raw as? String
                ?: throw IllegalArgumentException("Neplatná textová hodnota v záloze.")
            "boolean" -> raw as? Boolean
                ?: throw IllegalArgumentException("Neplatná logická hodnota v záloze.")
            "int" -> (raw as? Number)?.toLong()?.takeIf {
                it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
            }?.toInt() ?: throw IllegalArgumentException("Neplatná číselná hodnota v záloze.")
            "long" -> (raw as? String)?.toLongOrNull()
                ?: throw IllegalArgumentException("Neplatná celočíselná hodnota v záloze.")
            "float" -> (raw as? String)?.toFloatOrNull()?.takeIf { it.isFinite() }
                ?: throw IllegalArgumentException("Neplatná desetinná hodnota v záloze.")
            "string_set" -> {
                val array = raw as? JSONArray
                    ?: throw IllegalArgumentException("Neplatný seznam v záloze.")
                buildSet {
                    for (index in 0 until array.length()) {
                        val item = array.opt(index)
                        add(item as? String
                            ?: throw IllegalArgumentException("Seznam v záloze obsahuje neplatnou položku."))
                    }
                }
            }
            else -> throw IllegalArgumentException("Záloha obsahuje neznámý typ hodnoty.")
        }
    }

    private fun copyValues(values: Map<String, *>): Map<String, Any> =
        values.mapNotNull { (key, value) ->
            when (value) {
                is String, is Boolean, is Int, is Long, is Float ->
                    key to (value as Any)
                is Set<*> -> {
                    val strings = value.filterIsInstance<String>().toSet()
                    if (strings.size == value.size) key to strings else null
                }
                else -> null
            }
        }.toMap()

    private fun putValue(editor: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Set<*> -> {
                val strings = value.map {
                    it as? String ?: throw IllegalArgumentException("Neplatná sada hodnot.")
                }.toSet()
                editor.putStringSet(key, strings)
            }
            else -> throw IllegalArgumentException("Nepodporovaný typ studijních dat.")
        }
    }
}

private fun readBackupText(context: Context, uri: Uri): String {
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IllegalArgumentException("Vybraný soubor se nepodařilo otevřít.")
    return input.use { stream ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            require(output.size() + count <= STUDY_BACKUP_MAX_BYTES) {
                "Soubor zálohy je větší než povolených 5 MB."
            }
            output.write(buffer, 0, count)
        }
        String(output.toByteArray(), Charsets.UTF_8)
    }
}

@Composable
internal fun StudyDataBackupScreen(
    onBack: () -> Unit,
    onHome: () -> Unit,
    onRestored: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isBusy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<StudyDataBackupPayload?>(null) }

    val createBackup = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                isBusy = true
                statusMessage = null
                try {
                    withContext(Dispatchers.IO) {
                        val json = StudyDataBackup.export(context)
                        val output = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw IllegalArgumentException("Soubor pro zálohu se nepodařilo vytvořit.")
                        output.bufferedWriter(Charsets.UTF_8).use { it.write(json) }
                    }
                    statusIsError = false
                    statusMessage = "Záloha byla úspěšně uložena. Uchovej ji mimo tento telefon."
                } catch (failure: Exception) {
                    statusIsError = true
                    statusMessage = failure.message ?: "Zálohu se nepodařilo vytvořit."
                } finally {
                    isBusy = false
                }
            }
        }
    }

    val openBackup = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                isBusy = true
                statusMessage = null
                try {
                    val payload = withContext(Dispatchers.IO) {
                        StudyDataBackup.parse(readBackupText(context, uri))
                    }
                    pendingRestore = payload
                } catch (failure: Exception) {
                    statusIsError = true
                    statusMessage = failure.message ?: "Soubor není platná záloha."
                } finally {
                    isBusy = false
                }
            }
        }
    }

    if (pendingRestore != null) {
        val payload = pendingRestore!!
        val backupDate = runCatching {
            Instant.parse(payload.createdAt)
                .atZone(java.time.ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("d. M. yyyy"))
        }.getOrDefault("neznámého data")
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Obnovit studijní data?") },
            text = {
                Text(
                    "Záloha z " + backupDate + " obsahuje " + payload.storedValueCount + " uložených položek. " +
                        "Obnova nahradí současné výsledky, slovníčky, opakování a studijní cíle v tomto telefonu. " +
                        "Doporučujeme mít současná data nejprve vyexportovaná."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !isBusy,
                    onClick = {
                        pendingRestore = null
                        scope.launch {
                            isBusy = true
                            try {
                                withContext(Dispatchers.IO) {
                                    StudyDataBackup.restore(context, payload)
                                }
                                onRestored()
                                statusIsError = false
                                statusMessage = "Studijní data byla úspěšně obnovena."
                            } catch (failure: Exception) {
                                statusIsError = true
                                statusMessage = failure.message ?: "Obnovu se nepodařilo dokončit."
                            } finally {
                                isBusy = false
                            }
                        }
                    }
                ) { Text("Obnovit data") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) { Text("Zrušit") }
            }
        )
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            AppScreenHeader(title = "Záloha a obnova", onBack = onBack, onHome = onHome)

            Text(
                "Chraň si svůj studijní pokrok",
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 25.sp,
                lineHeight = 31.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                "Záloha uloží výsledky kurzů, rozřazovací test, osobní slovníčky, chytré opakování, denní cíle i historii učení do jednoho souboru JSON.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp,
                lineHeight = 21.sp
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(17.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Text("VYTVOŘIT ZÁLOHU", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                    Text(
                        "Vytvoří přenosný soubor, který můžeš uložit na disk, do počítače nebo do cloudového úložiště.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                    Button(
                        onClick = {
                            val date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
                            createBackup.launch("nemcina-na-jistotu-zaloha-$date.json")
                        },
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        shape = RoundedCornerShape(13.dp)
                    ) { Text("Exportovat studijní data", fontWeight = FontWeight.Bold) }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(17.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Text("OBNOVIT ZE ZÁLOHY", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                    Text(
                        "Vyber dříve vytvořený soubor zálohy. Nejdříve ověříme jeho formát a obsah; teprve potom se zeptáme na potvrzení obnovy.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                    OutlinedButton(
                        onClick = { openBackup.launch(arrayOf("application/json", "text/plain")) },
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        shape = RoundedCornerShape(13.dp)
                    ) { Text("Vybrat soubor zálohy", fontWeight = FontWeight.Bold) }
                }
            }

            if (isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            statusMessage?.let { message ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(15.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Text(
                        message,
                        modifier = Modifier.padding(15.dp),
                        color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                }
            }

            Spacer(Modifier.heightIn(min = 4.dp))
            Text(
                "Záloha neobsahuje výukový obsah aplikace ani stažený překladový model. Neobsahuje ani uvítací nastavení. Soubor může obsahovat osobní studijní historii, proto ho ukládej na bezpečné místo.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                lineHeight = 17.sp
            )
        }
    }
}
