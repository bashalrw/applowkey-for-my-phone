package com.wifimapper.app.data.repository

import android.content.Context
import com.wifimapper.app.data.model.SurveyProject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class SurveyStorageRepository(context: Context) {

    private val surveysDir = File(context.filesDir, "surveys").apply {
        if (!exists()) mkdirs()
    }

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun saveSurvey(project: SurveyProject): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val safeName = project.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val file = File(surveysDir, "$safeName.json")
            file.writeText(json.encodeToString(project))
            file
        }
    }

    suspend fun loadSurvey(projectId: String): Result<SurveyProject> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(surveysDir, "$projectId.json")
            json.decodeFromString<SurveyProject>(file.readText())
        }
    }

    suspend fun listSurveys(): List<SurveyProject> = withContext(Dispatchers.IO) {
        surveysDir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { file ->
                runCatching { json.decodeFromString<SurveyProject>(file.readText()) }.getOrNull()
            }
            ?.sortedByDescending { it.createdAtMs }
            ?: emptyList()
    }

    suspend fun deleteSurvey(projectId: String): Boolean = withContext(Dispatchers.IO) {
        File(surveysDir, "$projectId.json").delete()
    }
}
