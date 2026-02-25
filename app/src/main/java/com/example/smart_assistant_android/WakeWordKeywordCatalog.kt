package com.example.smart_assistant_android

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.getKeywordsFile
import java.util.Locale

/**
 * Reads and validates built-in offline wake-word labels from sherpa keywords file.
 */
object WakeWordKeywordCatalog {
    data class KeywordSpec(
        val label: String,
        val tokenText: String
    )

    data class ValidationResult(
        val catalogLoaded: Boolean,
        val catalogSize: Int,
        val supportedKeywords: List<String>,
        val unsupportedKeywords: List<String>
    )

    data class ResolvedStreamKeywords(
        val catalogLoaded: Boolean,
        val catalogSize: Int,
        val supportedLabels: List<String>,
        val unsupportedLabels: List<String>,
        val streamKeywords: List<String>
    )

    @Volatile
    private var cachedModelType: Int? = null

    @Volatile
    private var cachedKeywords: List<String>? = null

    @Volatile
    private var cachedKeywordMap: Map<String, String>? = null

    @Volatile
    private var cachedSpecs: List<KeywordSpec>? = null

    @Volatile
    private var cachedSpecMap: Map<String, KeywordSpec>? = null

    fun resolveKeywordsAssetPath(modelType: Int = AssistantConfig.SHERPA_KWS_MODEL_TYPE): String {
        return getKeywordsFile(type = modelType)
    }

    fun listAllKeywords(context: Context): List<String> {
        val catalog = ensureCatalog(context.applicationContext)
        return catalog.first
    }

    fun previewKeywords(context: Context, limit: Int = 8): List<String> {
        return listAllKeywords(context).take(limit)
    }

    fun listSupportedCharacters(context: Context): List<String> {
        val charset = linkedSetOf<Char>()
        for (keyword in listAllKeywords(context)) {
            for (ch in keyword) {
                if (isSupportedCharacter(ch)) {
                    charset.add(ch)
                }
            }
        }
        return charset.map { it.toString() }
    }

    fun previewSupportedCharacters(context: Context, limit: Int = 24): List<String> {
        return listSupportedCharacters(context).take(limit)
    }

    fun extractUnsupportedCharacters(
        context: Context,
        requestedKeywords: List<String>
    ): List<String> {
        val charset = listSupportedCharacters(context).toHashSet()
        val unsupported = linkedSetOf<String>()
        for (keyword in requestedKeywords) {
            for (ch in keyword) {
                val item = ch.toString()
                if (isSupportedCharacter(ch) && item !in charset) {
                    unsupported.add(item)
                }
            }
        }
        return unsupported.toList()
    }

    fun chooseFallbackKeywords(context: Context, preferred: List<String>): List<String> {
        val validation = validate(context, preferred)
        if (!validation.catalogLoaded) {
            return preferred
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        }

        if (validation.supportedKeywords.isNotEmpty()) {
            return validation.supportedKeywords
        }

        val first = listAllKeywords(context).firstOrNull()
        return if (first.isNullOrBlank()) emptyList() else listOf(first)
    }

    fun resolveSupportedStreamKeywords(
        context: Context,
        requestedKeywords: List<String>
    ): ResolvedStreamKeywords {
        val normalizedRequested = requestedKeywords
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val (_, labelMap, specMap) = ensureCatalogWithSpecs(context.applicationContext)
        if (labelMap.isEmpty() || specMap.isEmpty()) {
            return ResolvedStreamKeywords(
                catalogLoaded = false,
                catalogSize = 0,
                supportedLabels = emptyList(),
                unsupportedLabels = normalizedRequested,
                streamKeywords = emptyList()
            )
        }

        val supportedLabels = mutableListOf<String>()
        val streamKeywords = mutableListOf<String>()
        val unsupportedLabels = mutableListOf<String>()

        for (requested in normalizedRequested) {
            val spec = specMap[normalizeText(requested)]
            if (spec == null) {
                unsupportedLabels += requested
                continue
            }
            if (!supportedLabels.contains(spec.label)) {
                supportedLabels += spec.label
            }
            if (!streamKeywords.contains(spec.tokenText)) {
                streamKeywords += spec.tokenText
            }
        }

        return ResolvedStreamKeywords(
            catalogLoaded = true,
            catalogSize = labelMap.size,
            supportedLabels = supportedLabels,
            unsupportedLabels = unsupportedLabels,
            streamKeywords = streamKeywords
        )
    }

    fun validate(context: Context, requestedKeywords: List<String>): ValidationResult {
        val normalizedRequested = requestedKeywords
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val (catalog, keywordMap) = ensureCatalog(context.applicationContext)
        if (catalog.isEmpty() || keywordMap.isEmpty()) {
            return ValidationResult(
                catalogLoaded = false,
                catalogSize = 0,
                supportedKeywords = emptyList(),
                unsupportedKeywords = normalizedRequested
            )
        }

        val supported = mutableListOf<String>()
        val unsupported = mutableListOf<String>()

        for (requested in normalizedRequested) {
            val canonical = keywordMap[normalizeText(requested)]
            if (canonical == null) {
                unsupported += requested
            } else if (!supported.contains(canonical)) {
                supported += canonical
            }
        }

        return ValidationResult(
            catalogLoaded = true,
            catalogSize = catalog.size,
            supportedKeywords = supported,
            unsupportedKeywords = unsupported
        )
    }

    private fun ensureCatalog(context: Context): Pair<List<String>, Map<String, String>> {
        val (labels, labelMap, _) = ensureCatalogWithSpecs(context)
        return labels to labelMap
    }

    private fun ensureCatalogWithSpecs(
        context: Context
    ): Triple<List<String>, Map<String, String>, Map<String, KeywordSpec>> {
        val modelType = AssistantConfig.SHERPA_KWS_MODEL_TYPE
        val cachedType = cachedModelType
        val cachedList = cachedKeywords
        val cachedMap = cachedKeywordMap
        val cachedSpecLookup = cachedSpecMap
        if (cachedType == modelType && cachedList != null && cachedMap != null && cachedSpecLookup != null) {
            return Triple(cachedList, cachedMap, cachedSpecLookup)
        }

        synchronized(this) {
            val currentType = cachedModelType
            val currentList = cachedKeywords
            val currentMap = cachedKeywordMap
            val currentSpecLookup = cachedSpecMap
            if (currentType == modelType && currentList != null && currentMap != null && currentSpecLookup != null) {
                return Triple(currentList, currentMap, currentSpecLookup)
            }

            val specs = loadKeywordSpecsFromAsset(context, modelType)
            val labels = specs.map { it.label }.distinct()
            val map = labels.associateBy { normalizeText(it) }
            val specMap = specs.associateBy { normalizeText(it.label) }

            cachedModelType = modelType
            cachedKeywords = labels
            cachedKeywordMap = map
            cachedSpecs = specs
            cachedSpecMap = specMap
            return Triple(labels, map, specMap)
        }
    }

    private fun loadKeywordSpecsFromAsset(context: Context, modelType: Int): List<KeywordSpec> {
        val assetPath = resolveKeywordsAssetPath(modelType)
        return try {
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.map { it.trim() }
                    .filter { it.isNotBlank() && !it.startsWith("#") }
                    .mapNotNull { line ->
                        val idx = line.lastIndexOf('@')
                        if (idx < 0 || idx == line.length - 1) {
                            null
                        } else {
                            val tokenText = line.substring(0, idx).trim()
                            val label = line.substring(idx + 1).trim()
                            if (tokenText.isBlank() || label.isBlank()) {
                                null
                            } else {
                                KeywordSpec(label = label, tokenText = tokenText)
                            }
                        }
                    }
                    .distinctBy { it.label }
                    .toList()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load wake-word catalog from asset: $assetPath", e)
            emptyList()
        }
    }

    private fun normalizeText(raw: String): String {
        return raw
            .lowercase(Locale.SIMPLIFIED_CHINESE)
            .replace(NORMALIZE_REGEX, "")
    }

    private fun isSupportedCharacter(ch: Char): Boolean {
        return Character.isLetterOrDigit(ch) || Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN
    }

    private const val TAG = "WakeWordKeywordCatalog"
    private val NORMALIZE_REGEX = Regex("[\\s\\p{Punct}，。！？、；：‘’“”（）【】《》]+")
}
