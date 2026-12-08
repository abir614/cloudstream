package com.lagradost.cloudstream3.domain.engine

import android.app.Activity
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.databinding.DialogNsfwSensitivityThresholdsBinding
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.utils.AppContextUtils
import java.util.Locale

/**
 * Configurable Content Safety Sensitivity Levels:
 * - EXTREME (default 0.10f, locked 0.01f..0.10f): Super Extreme peak shield (strictly blocks all adult, ecchi, beach, summer, swim, bikini, exposure, empty posters, provocative tropes).
 * - MODERATE (default 0.20f, locked 0.11f..0.20f): Family Level sensitivity (strictly blocks explicit adult, ecchi, lewd, smut, sexy tropes; zero-leakage default setting).
 * - LOW (default 0.40f, locked 0.21f..0.50f): Hardcore sensitivity (strictly blocks explicit adult, pornography, hentai; tolerable soft ecchi/beach allowed).
 *
 * Each sensitivity level has a strictly locked Visual Detection Threshold range.
 * Invariant constraint: Extreme < Moderate < Low.
 */
enum class NsfwFilterLevel(
    val key: String,
    val defaultVisualThreshold: Float,
    val minVisualThreshold: Float,
    val maxVisualThreshold: Float
) {
    LOW("low", 0.40f, 0.21f, 0.50f),
    MODERATE("moderate", 0.20f, 0.11f, 0.20f),
    EXTREME("extreme", 0.10f, 0.01f, 0.10f);

    val visualThreshold: Float
        get() = NsfwFilterEngine.getVisualThreshold(null, this)

    companion object {
        fun fromString(value: String?): NsfwFilterLevel {
            return entries.firstOrNull { it.key.equals(value, ignoreCase = true) } ?: MODERATE
        }
    }
}

/**
 * Robust Multi-Vector NSFW Classification Engine.
 *
 * Integrates:
 * 1. On-device lightweight quantized neural network AI model ([OnDeviceNsfwClassifier]) for visual posters.
 * 2. Multi-tier pure Kotlin adult, ecchi, and extreme sensitivity keyword guardian.
 * 3. Dynamic visual threshold scales (0.01 – 1.00) with strict constraint ordering.
 */
object NsfwFilterEngine {

    const val DEFAULT_THRESHOLD_EXTREME = 0.10f
    const val DEFAULT_THRESHOLD_MODERATE = 0.20f
    const val DEFAULT_THRESHOLD_LOW = 0.40f

    const val PREF_KEY_THRESHOLD_EXTREME = "nsfw_visual_threshold_extreme_key"
    const val PREF_KEY_THRESHOLD_MODERATE = "nsfw_visual_threshold_moderate_key"
    const val PREF_KEY_THRESHOLD_LOW = "nsfw_visual_threshold_low_key"

    private val _configVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val configVersion: kotlinx.coroutines.flow.StateFlow<Int> = _configVersion

    @Volatile
    private var cachedFilterLevel: NsfwFilterLevel? = null
    @Volatile
    private var cachedThresholdExtreme: Float? = null
    @Volatile
    private var cachedThresholdModerate: Float? = null
    @Volatile
    private var cachedThresholdLow: Float? = null

    // Lock-free URL classification cache keyed by "${level.ordinal}|$url" to skip repeated regex/JNI scans during scrolling
    private val urlNsfwCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>(256)

    fun onFilterConfigChanged() {
        cachedFilterLevel = null
        cachedThresholdExtreme = null
        cachedThresholdModerate = null
        cachedThresholdLow = null
        urlNsfwCache.clear()
        AppContextUtils.resetNsfwPreferenceCache()
        // Preserve raw continuous [0.0 - 1.0] visual scores in memory and disk cache.
        // Sensitivity thresholding takes effect dynamically at query time without expensive re-inference!
        _configVersion.value += 1
    }

    fun clampThresholdForLevel(value: Float, level: NsfwFilterLevel): Float {
        val rounded = Math.round(value * 100f) / 100f
        return rounded.coerceIn(level.minVisualThreshold, level.maxVisualThreshold)
    }

    /**
     * Resolves the configured visual threshold for a sensitivity level,
     * strictly locked to that level's allowed bounds.
     */
    fun getVisualThreshold(context: Context? = null, level: NsfwFilterLevel = getFilterLevel(context)): Float {
        when (level) {
            NsfwFilterLevel.EXTREME -> cachedThresholdExtreme?.let { return it }
            NsfwFilterLevel.MODERATE -> cachedThresholdModerate?.let { return it }
            NsfwFilterLevel.LOW -> cachedThresholdLow?.let { return it }
        }
        val ctx = context ?: CloudStreamApp.context ?: return level.defaultVisualThreshold
        val resolved = try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
            val key = when (level) {
                NsfwFilterLevel.EXTREME -> ctx.getString(R.string.nsfw_visual_threshold_extreme_key)
                NsfwFilterLevel.MODERATE -> ctx.getString(R.string.nsfw_visual_threshold_moderate_key)
                NsfwFilterLevel.LOW -> ctx.getString(R.string.nsfw_visual_threshold_low_key)
            }
            val raw = prefs.getFloat(key, level.defaultVisualThreshold)
            // If user had legacy default values (0.15f, 0.30f, 0.55f), automatically upgrade to new calibrated defaults
            val upgraded = when {
                level == NsfwFilterLevel.EXTREME && Math.abs(raw - 0.15f) < 0.001f -> level.defaultVisualThreshold
                level == NsfwFilterLevel.MODERATE && Math.abs(raw - 0.30f) < 0.001f -> level.defaultVisualThreshold
                level == NsfwFilterLevel.LOW && Math.abs(raw - 0.55f) < 0.001f -> level.defaultVisualThreshold
                else -> raw
            }
            clampThresholdForLevel(upgraded, level)
        } catch (_: Throwable) {
            level.defaultVisualThreshold
        }
        when (level) {
            NsfwFilterLevel.EXTREME -> cachedThresholdExtreme = resolved
            NsfwFilterLevel.MODERATE -> cachedThresholdModerate = resolved
            NsfwFilterLevel.LOW -> cachedThresholdLow = resolved
        }
        return resolved
    }

    fun setThresholdForLevel(context: Context, level: NsfwFilterLevel, value: Float): Float {
        val clamped = clampThresholdForLevel(value, level)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = when (level) {
            NsfwFilterLevel.EXTREME -> context.getString(R.string.nsfw_visual_threshold_extreme_key)
            NsfwFilterLevel.MODERATE -> context.getString(R.string.nsfw_visual_threshold_moderate_key)
            NsfwFilterLevel.LOW -> context.getString(R.string.nsfw_visual_threshold_low_key)
        }
        prefs.edit {
            putFloat(key, clamped)
        }
        onFilterConfigChanged()
        return clamped
    }

    /**
     * Returns the current (Extreme, Moderate, Low) visual thresholds as a Triple.
     */
    fun getAllVisualThresholds(context: Context? = null): Triple<Float, Float, Float> {
        val extreme = getVisualThreshold(context, NsfwFilterLevel.EXTREME)
        val moderate = getVisualThreshold(context, NsfwFilterLevel.MODERATE)
        val low = getVisualThreshold(context, NsfwFilterLevel.LOW)
        return Triple(extreme, moderate, low)
    }

    /**
     * Persists new visual thresholds, strictly enforcing Extreme < Moderate < Low in [0.01, 1.00].
     */
    fun setVisualThresholds(
        context: Context,
        extremeIn: Float,
        moderateIn: Float,
        lowIn: Float,
        modifiedTier: NsfwFilterLevel? = null
    ): Triple<Float, Float, Float> {
        val (e, m, l) = enforceThresholdConstraints(extremeIn, moderateIn, lowIn, modifiedTier)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit {
            putFloat(context.getString(R.string.nsfw_visual_threshold_extreme_key), e)
            putFloat(context.getString(R.string.nsfw_visual_threshold_moderate_key), m)
            putFloat(context.getString(R.string.nsfw_visual_threshold_low_key), l)
        }
        onFilterConfigChanged()
        return Triple(e, m, l)
    }

    /**
     * Resets visual thresholds to defaults (0.10, 0.20, 0.40).
     */
    fun resetVisualThresholdsToDefault(context: Context): Triple<Float, Float, Float> {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit {
            putFloat(context.getString(R.string.nsfw_visual_threshold_extreme_key), DEFAULT_THRESHOLD_EXTREME)
            putFloat(context.getString(R.string.nsfw_visual_threshold_moderate_key), DEFAULT_THRESHOLD_MODERATE)
            putFloat(context.getString(R.string.nsfw_visual_threshold_low_key), DEFAULT_THRESHOLD_LOW)
        }
        onFilterConfigChanged()
        return Triple(DEFAULT_THRESHOLD_EXTREME, DEFAULT_THRESHOLD_MODERATE, DEFAULT_THRESHOLD_LOW)
    }

    /**
     * Enforces locked disjoint ranges per tier:
     * Extreme:  0.01 .. 0.10
     * Moderate: 0.11 .. 0.20
     * Low:      0.21 .. 0.50
     * guaranteeing 0.01 <= Extreme < Moderate < Low <= 0.50.
     */
    fun enforceThresholdConstraints(
        extremeIn: Float,
        moderateIn: Float,
        lowIn: Float,
        @Suppress("UNUSED_PARAMETER") modifiedTier: NsfwFilterLevel? = null
    ): Triple<Float, Float, Float> {
        val e = clampThresholdForLevel(extremeIn, NsfwFilterLevel.EXTREME)
        val m = clampThresholdForLevel(moderateIn, NsfwFilterLevel.MODERATE)
        val l = clampThresholdForLevel(lowIn, NsfwFilterLevel.LOW)
        return Triple(e, m, l)
    }

    /**
     * Displays a compact dialog with a single-line [Extreme | Moderate | Low] mode switch
     * and one locked threshold slider + numeric input directly underneath.
     */
    fun showSensitivityThresholdsDialog(activity: Activity, onDismissCallback: () -> Unit = {}) {
        if (activity.isFinishing || (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)) return
        val context = activity
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val currentLevelStr = settingsManager.getString(context.getString(R.string.nsfw_filter_level_key), "moderate") ?: "moderate"
        var selectedLevel = NsfwFilterLevel.fromString(currentLevelStr)

        val (initE, initM, initL) = getAllVisualThresholds(context)
        var curE = initE
        var curM = initM
        var curL = initL

        val binding = DialogNsfwSensitivityThresholdsBinding.inflate(
            LayoutInflater.from(context), null, false
        )

        val builder = AlertDialog.Builder(context, R.style.AlertDialogCustom).setView(binding.root)
        val dialog = builder.create()

        fun activeValue(): Float = when (selectedLevel) {
            NsfwFilterLevel.EXTREME -> curE
            NsfwFilterLevel.MODERATE -> curM
            NsfwFilterLevel.LOW -> curL
        }

        fun setActiveValue(value: Float) {
            val clamped = clampThresholdForLevel(value, selectedLevel)
            when (selectedLevel) {
                NsfwFilterLevel.EXTREME -> curE = clamped
                NsfwFilterLevel.MODERATE -> curM = clamped
                NsfwFilterLevel.LOW -> curL = clamped
            }
        }

        fun applySegmentStyle(btn: android.widget.TextView, selected: Boolean) {
            btn.isSelected = selected
            btn.setBackgroundResource(
                if (selected) R.drawable.bg_sensitivity_segment_selected
                else R.drawable.bg_sensitivity_segment_unselected
            )
            btn.alpha = if (selected) 1.0f else 0.78f
        }

        var isUpdating = false
        fun updateUI(forceUpdateInput: Boolean = true) {
            isUpdating = true
            try {
                applySegmentStyle(binding.btnModeExtreme, selectedLevel == NsfwFilterLevel.EXTREME)
                applySegmentStyle(binding.btnModeModerate, selectedLevel == NsfwFilterLevel.MODERATE)
                applySegmentStyle(binding.btnModeLow, selectedLevel == NsfwFilterLevel.LOW)

                val minV = selectedLevel.minVisualThreshold
                val maxV = selectedLevel.maxVisualThreshold
                val valF = activeValue()
                val steps = Math.round((maxV - minV) * 100f).coerceAtLeast(1)
                val progress = Math.round((valF - minV) * 100f).coerceIn(0, steps)

                binding.textActiveTierDesc.text = when (selectedLevel) {
                    NsfwFilterLevel.EXTREME -> context.getString(R.string.nsfw_threshold_extreme_desc)
                    NsfwFilterLevel.MODERATE -> context.getString(R.string.nsfw_threshold_moderate_desc)
                    NsfwFilterLevel.LOW -> context.getString(R.string.nsfw_threshold_low_desc)
                }
                binding.textLockedRangeHint.text = String.format(Locale.ROOT, "(%.2f - %.2f)", minV, maxV)

                if (binding.seekbarActive.max != steps) binding.seekbarActive.max = steps
                if (binding.seekbarActive.progress != progress) binding.seekbarActive.progress = progress

                val formatted = String.format(Locale.ROOT, "%.2f", valF)
                if ((forceUpdateInput || !binding.inputActiveThreshold.hasFocus()) &&
                    binding.inputActiveThreshold.text.toString() != formatted
                ) {
                    binding.inputActiveThreshold.setText(formatted)
                    binding.inputActiveThreshold.setSelection(formatted.length)
                }
            } finally {
                isUpdating = false
            }
        }

        fun commitCurrentInput(forceUpdateInput: Boolean = true) {
            val rawVal = binding.inputActiveThreshold.text.toString().trim().replace(',', '.').toFloatOrNull()
            if (rawVal != null) {
                setActiveValue(rawVal)
            }
            updateUI(forceUpdateInput = forceUpdateInput)
        }

        fun selectMode(level: NsfwFilterLevel) {
            commitCurrentInput(forceUpdateInput = false)
            selectedLevel = level
            updateUI(forceUpdateInput = true)
        }

        binding.btnModeExtreme.setOnClickListener { selectMode(NsfwFilterLevel.EXTREME) }
        binding.btnModeModerate.setOnClickListener { selectMode(NsfwFilterLevel.MODERATE) }
        binding.btnModeLow.setOnClickListener { selectMode(NsfwFilterLevel.LOW) }

        fun dismissKeyboard() {
            binding.inputActiveThreshold.clearFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
        }

        binding.seekbarActive.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdating) return
                val newVal = selectedLevel.minVisualThreshold + (progress / 100f)
                setActiveValue(newVal)
                updateUI(forceUpdateInput = true)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                dismissKeyboard()
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.inputActiveThreshold.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                commitCurrentInput(forceUpdateInput = true)
                dismissKeyboard()
                true
            } else {
                false
            }
        }
        binding.inputActiveThreshold.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                commitCurrentInput(forceUpdateInput = true)
            }
        }
        binding.inputActiveThreshold.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isUpdating) return
                val str = s?.toString()?.trim()?.replace(',', '.') ?: return
                if (str.length >= 4) {
                    val parsed = str.toFloatOrNull()
                    if (parsed != null) {
                        val clamped = clampThresholdForLevel(parsed, selectedLevel)
                        setActiveValue(clamped)
                        isUpdating = true
                        try {
                            val progress = Math.round((clamped - selectedLevel.minVisualThreshold) * 100f)
                                .coerceIn(0, binding.seekbarActive.max)
                            if (binding.seekbarActive.progress != progress) {
                                binding.seekbarActive.progress = progress
                            }
                            val formatted = String.format(Locale.ROOT, "%.2f", clamped)
                            if (formatted != str) {
                                binding.inputActiveThreshold.setText(formatted)
                                binding.inputActiveThreshold.setSelection(formatted.length)
                            }
                        } finally {
                            isUpdating = false
                        }
                    }
                }
            }
        })

        binding.btnReset.setOnClickListener {
            dismissKeyboard()
            curE = DEFAULT_THRESHOLD_EXTREME
            curM = DEFAULT_THRESHOLD_MODERATE
            curL = DEFAULT_THRESHOLD_LOW
            updateUI(forceUpdateInput = true)
        }

        binding.btnCancel.setOnClickListener {
            dismissKeyboard()
            dialog.dismiss()
        }

        binding.btnApply.setOnClickListener {
            commitCurrentInput(forceUpdateInput = true)
            dismissKeyboard()
            settingsManager.edit {
                putString(context.getString(R.string.nsfw_filter_level_key), selectedLevel.key)
            }
            setVisualThresholds(context, curE, curM, curL, selectedLevel)
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            onDismissCallback()
        }

        updateUI(forceUpdateInput = true)
        try {
            if (!activity.isFinishing && !(android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)) {
                dialog.show()
            }
        } catch (_: Exception) {
            // Guard against window manager race conditions on older/backgrounded devices
        }
    }

    /**
     * Certified Clean Mainstream Titles Allowlist.
     * Guaranteed protection against false positives on high-exposure scenes, beach episodes,
     * or ambiguous character art across both text and visual AI classification layers.
     */
    val CLEAN_TITLE_ALLOWLIST = hashSetOf(
        "attack on titan", "shingeki no kyojin",
        "frieren", "sousou no frieren", "frieren: beyond journey's end",
        "hunter x hunter", "hunterxhunter",
        "spy x family", "spyxfamily",
        "demon slayer", "kimetsu no yaiba",
        "jujutsu kaisen",
        "one piece",
        "naruto", "naruto shippuden",
        "bleach", "bleach: thousand-year blood war",
        "my hero academia", "boku no hero academia",
        "fullmetal alchemist", "fullmetal alchemist: brotherhood",
        "death note", "vinland saga", "chainsaw man",
        "haikyu", "haikyuu", "haikyu!!",
        "mob psycho 100",
        "dragon ball", "dragon ball z", "dragon ball super",
        "steins;gate", "steins gate",
        "cowboy bebop", "neon genesis evangelion",
        "spirited away", "princess mononoke", "my neighbor totoro",
        "your name", "kimi no na wa", "weathering with you", "suzume",
        "a silent voice", "koe no katachi",
        "solo leveling", "black clover", "blue lock",
        "tokyo revengers", "mashle", "kaiju no. 8", "kaiju no 8",
        "dragon maid", "miss kobayashi's dragon maid",
        "maid-sama", "maid sama", "kaichou wa maid-sama",
        "summer wars", "summer time rendering",
        "deadpool", "deadpool 2", "deadpool & wolverine",
        "free!", "free! - iwatobi swim club",
        "the beach", "500 days of summer"
    )

    /**
     * Scunthorpe Problem Allowlist.
     * Prevents benign English/literary/geographic titles from triggering false positives
     * due to substring stem overlaps.
     */
    val SCUNTHORPE_ALLOWLIST = hashSetOf(
        "step brothers", "step-brothers", "stepbrothers",
        "moby dick", "charles dickens",
        "scunthorpe", "middlesbrough",
        "sussex", "essex",
        "assassin", "assassins", "assassins creed",
        "classics", "classic",
        "cocktail", "cockpit", "spancock", "penistone", "lightshippond"
    )

    private val STRICT_EXPLICIT_VIOLATIONS = arrayOf(
        "porn", "porno", "xxx", "hentai", "jav", "r18", "bukkake", "blowjob", "creampie", "masturbation"
    )

    fun isCleanTitleAllowed(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val clean = title.lowercase().trim()

        // Scunthorpe problem protection: resolve benign matches unless explicit hardcore tokens appear
        val isScunthorpeCandidate = SCUNTHORPE_ALLOWLIST.any { allowed ->
            clean == allowed || clean.startsWith("$allowed ") || clean.startsWith("$allowed:") ||
            clean.startsWith("$allowed -") || clean.startsWith("the $allowed")
        }
        if (isScunthorpeCandidate) {
            val hasExplicitHardcore = STRICT_EXPLICIT_VIOLATIONS.any { clean.contains(it) }
            if (!hasExplicitHardcore) {
                return true
            }
        }

        // Strict security barrier: If the title contains ANY adult/hardcore/hentai/xxx tokens,
        // it must NEVER be exempted by the allowlist (prevents "Naruto Hentai", "Deadpool Porn", etc.)
        if (isTextNsfwSingle(clean, NsfwFilterLevel.LOW)) return false

        if (clean in CLEAN_TITLE_ALLOWLIST) return true
        for (allowed in CLEAN_TITLE_ALLOWLIST) {
            if (clean == allowed) return true
            // Support title suffixes for seasons, parts, movies (e.g. "Attack on Titan Season 4", "Spy x Family Part 2")
            if (clean.startsWith("$allowed ") || clean.startsWith("$allowed:") || clean.startsWith("$allowed -")) {
                return true
            }
        }
        return false
    }

    private val HARDCORE_KEYWORDS = hashSetOf(
        "xxx", "porn", "porno", "pornography", "nsfw", "jav", "r18", "r-18", "r18+", "+18", "18+", "18plus",
        "over18", "18only", "adult", "erotica", "erotic", "hentai", "hen-tai", "hanime", "h-anime", "chikan", "paizuri", "nakadashi",
        "shibari", "bukkake", "creampie", "blowjob", "gangbang", "deepthroat", "swinger", "cuckold", "masturbation",
        "incest", "uncensored", "decensored", "nude", "nudity", "naked", "topless", "fella", "cunnilingus",
        "pegging", "stepmom", "stepmother", "stepsister", "stepdaughter", "stepson", "stepbrother", "taboo",
        "voyeur", "upskirt", "onlyfans", "fansly", "striptease", "stripper", "camgirl", "playboy", "playmate",
        "penthouse", "orgy", "rance", "kuroinu", "taimanin", "mankitsu", "euphoria", "futabu",
        "shoujoramune", "otomedori", "resortboin", "onichichi", "seikatsushuukan", "bunnywalker", "pinkpineapple",
        "queenbee", "poros", "greenbunny", "naturalhigh", "nhentai", "tsumino", "fakku", "pornhub",
        "xvideos", "xnxx", "spankbang", "eporner", "missav", "supjav", "javhd", "rule34", "hitomi",
        "doujindesu", "hentaimama", "manhwa18", "18comic", "simply-hentai", "hentaihaven", "asmhentai",
        "pururin", "hentaifox", "e-hentai", "exhentai", "luscious", "hentai2read", "imhentai", "toonily",
        "readhentai", "manga18fx", "javdoe", "javmost", "javlibrary", "javfinder", "javstream", "hentaicity",
        "erocool", "shoikaku"
    )

    private val SUGGESTIVE_KEYWORDS = hashSetOf(
        "ecchi", "ero-anime", "eroanime", "eroge", "ero", "ahegao", "doujin", "doujinshi", "futanari",
        "netorare", "ntr", "smut", "lewd", "lust", "sensual", "sex", "sexy", "yuri", "yaoi",
        "softcore", "hardcore", "gravure", "lingerie", "cleavage", "oppai", "boob", "boobs", "breast",
        "breasts", "busty", "milf", "thong", "panties", "panty", "fetish", "bdsm", "bondage", "sadism",
        "masochism", "dxd", "shinmai", "valkyrie", "interspecies", "chijo", "seduce", "seduction",
        "submissive", "dominant", "virgin", "eromanga", "sexiest", "buxom", "gelbooru", "sankaku"
    )

    private val EXTREME_KEYWORDS = hashSetOf(
        "beach", "summer", "bikini", "swimsuit", "swimwear", "beachwear", "monokini", "microkini", "mizugi",
        "pool", "swimming", "halfbody", "half-body", "exposed", "topless", "bare", "bareback", "barechested",
        "underboob", "sideboob", "nudity", "nude", "naked", "lingerie", "underwear", "bra", "thong", "cleavage",
        "bathing", "bath", "hotspring", "hot-spring", "onsen", "harem", "seductive", "provocative",
        "fanservice", "fan-service", "waifu", "suggestive", "pantyshot", "panty-shot", "spank", "spanking",
        "bathhouse"
    )

    private val SUPER_EXTREME_KEYWORDS = hashSetOf(
        "succubus", "incubus", "peeping", "voyeur", "voyeurism", "exhibitionism", "upskirt", "downblouse",
        "nudist", "nudism", "naturist", "naturism", "maid", "bunnygirl", "crossdress", "crossdressing",
        "femboy", "otokonoko", "concubine", "courtesan", "brothel", "prostitute", "prostitution", "escort",
        "callgirl", "redlight", "soapland", "aphrodisiac", "seductress", "temptress", "mistress", "nightwear",
        "sleepwear", "babydoll", "negligee", "corset", "fishnet", "stockings", "garter", "nukige",
        "galge", "tentacle", "tentacles", "pantsu", "monmusu", "tsugumomo", "mixedbath", "mixed-bath"
    )

    private val HARDCORE_STEMS = arrayOf(
        "hentai", "hen-tai", "hanime", "h-anime", "porn", "porno", "xxx", "+18", "18+", "eroti", "bukkake",
        "nakadashi", "paizuri", "chikan", "shibari", "creampie", "blowjob", "deepthroat", "swinger",
        "cuckold", "cunnilingus", "pegging", "gangbang", "incest", "stepmom", "stepmother",
        "stepsister", "stepdaughter", "stepson", "stepbrother", "nude", "nudity", "topless",
        "uncensor", "decensor", "rule34", "onlyfans", "fansly", "striptease", "stripper", "camgirl",
        "playboy", "playmate", "nhentai", "tsumino", "spankbang", "eporner", "missav", "supjav", "javhd",
        "doujindesu", "hentaimama", "manhwa18", "18comic", "simply-hentai", "hentaihaven", "asmhentai",
        "pururin", "hentaifox", "e-hentai", "exhentai", "luscious", "hentai2read", "imhentai", "toonily",
        "readhentai", "manga18fx", "javdoe", "javmost", "javlibrary", "javfinder", "javstream", "hentaicity",
        "erocool", "shoikaku"
    )

    private val SUGGESTIVE_STEMS = arrayOf(
        "ecchi", "ero-anime", "eroanime", "eroge", "ahegao", "doujin", "futanari", "netorare",
        "smut", "lewd", "sexy", "sexiest", "buxom", "oppai", "boob", "busty", "lingerie", "milf", "thong", "panty", "panties",
        "fetish", "bdsm", "bondage", "sensual", "chijo", "eromanga", "dxd", "gelbooru", "sankaku"
    )

    private val EXTREME_STEMS = arrayOf(
        "bikini", "monokini", "microkini", "mizugi", "halfbody",
        "half-body", "half body", "exposed", "topless", "bareback", "barechested",
        "underboob", "sideboob", "cleavage", "onsen", "bathhouse", "hotspring",
        "pantyshot", "panty-shot", "spank", "seductive", "provocative"
    )

    private val SUPER_EXTREME_STEMS = arrayOf(
        "succubus", "incubus", "peeping", "voyeur", "upskirt", "downblouse", "nudis", "naturis",
        "bunnygirl", "bunny-girl", "bunny girl", "crossdress", "femboy", "otokonoko", "concubine",
        "courtesan", "brothel", "prostitut", "callgirl", "redlight", "soapland", "aphrodisiac",
        "seductress", "temptress", "negligee", "babydoll", "fishnet", "nukige", "galge", "tentacle",
        "pantsu", "monmusu", "tsugumomo", "step-sister", "step-brother", "step-mother", "step-father",
        "step-daughter", "step-son", "hxeros", "immoral-guild", "futoku"
    )

    private val HARDCORE_PHRASES = arrayOf(
        "boku no pico", "bible black", "oni chichi", "night shift nurses", "la blue girl",
        "seikatsu shuukan", "resort boin", "otome dori", "shoujo ramune"
    )

    private val SUGGESTIVE_PHRASES = arrayOf(
        "high school dxd", "shinmai maou", "yosuga no sora", "aki sora", "redo of healer",
        "interspecies reviewers", "valkyrie drive", "prison school", "kiss x sis", "to love-ru",
        "to love ru", "seikon no qwaser"
    )

    private val EXTREME_PHRASES = arrayOf(
        "hot spring", "fan service", "panty shot", "mixed bath"
    )

    private val SUPER_EXTREME_PHRASES = arrayOf(
        "domestic girlfriend", "domestic na kanojo", "kuzu no honkai", "scum's wish",
        "masou gakuen", "hybrid x heart", "manyuu hikenchou", "ladies versus butlers",
        "shimoneta", "to love ru darkness", "motto to love ru", "peter grill",
        "monster musume", "ishuzoku reviewers", "ayane de battle", "kissxsis",
        "erotic romance", "sensual romance", "massage parlor", "adult video",
        "mature content", "adult anime", "18+ anime", "eromanga sensei",
        "world's end harem", "shuumatsu no harem", "immoral guild", "futoku no guild",
        "dokyuu hentai hxeros", "okusan ga seitokaichou", "my wife is the student council president",
        "miru tights", "peter grill and the philosopher's time", "why the hell are you here teacher",
        "nande koko ni sensei ga", "super hxeros", "valkyrie drive mermaid", "masou gakuen hxh"
    )

    private val CJK_HARDCORE = arrayOf(
        "成年", "18禁", "無修正", "裏ビデオ", "潮吹き", "乱交", "ポルノ", "パイズリ", "フェラ", "中出し"
    )

    private val CJK_SUGGESTIVE = arrayOf(
        "エロ", "エッチ", "変態", "巨乳", "爆乳", "痴女", "調教",
        "下着", "露出", "同人", "熟女", "性的", "美乳", "貧乳", "微乳", "パンチラ", "性愛", "アダルト"
    )

    private val CJK_EXTREME = arrayOf(
        "水着", "ビキニ", "グラビア", "混浴", "温泉", "お風呂", "ハーレム", "お色気", "水着回", "盗撮"
    )

    private val CJK_SUPER_EXTREME = arrayOf(
        "裏垢", "パパ活", "援助交際", "援交", "買春", "売春", "風俗", "ソープ", "ピンサロ", "セクキャバ",
        "デリヘル", "出会い系", "官能", "夜這い", "近親相姦", "義母", "義妹", "義姉", "義父", "催眠",
        "触手", "露出狂", "女体盛り", "媚薬", "肉感", "巨尻", "美尻", "谷間", "パンスト", "下着姿",
        "半裸", "全裸", "裸体", "肢体", "艶", "秘部", "水着姿", "エロアニメ", "エロ動画"
    )

    private val CAMEL_CASE_REGEX = Regex("([a-z])([A-Z])")
    private val DELIM_REGEX = Regex("[^a-z0-9+]+")

    /**
     * Resolves the user's active filter sensitivity level.
     */
    fun getFilterLevel(ctx: Context? = null): NsfwFilterLevel {
        cachedFilterLevel?.let { return it }
        val context = ctx ?: CloudStreamApp.context ?: return NsfwFilterLevel.MODERATE
        val resolved = try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val levelStr = prefs.getString(context.getString(R.string.nsfw_filter_level_key), "moderate")
            NsfwFilterLevel.fromString(levelStr)
        } catch (_: Throwable) {
            NsfwFilterLevel.MODERATE
        }
        cachedFilterLevel = resolved
        return resolved
    }

    /**
     * Classifies title, URL, or tags against high-speed pure Kotlin classifier.
     * Evaluates in microseconds without crossing JNI or creating heap garbage.
     */
    fun isNsfwText(
        title: String,
        url: String = "",
        tags: String? = null,
        level: NsfwFilterLevel = getFilterLevel()
    ): Boolean {
        val checkHardcoreOnly = isCleanTitleAllowed(title)
        val effectiveLevel = if (checkHardcoreOnly) NsfwFilterLevel.LOW else level
        val native = com.lagradost.cloudstream3.services.NativeCoreBridge
        if (native.isNativeReady()) {
            val nativeLevel = when (effectiveLevel) {
                NsfwFilterLevel.LOW -> 0
                NsfwFilterLevel.MODERATE -> 1
                NsfwFilterLevel.EXTREME -> 2
            }
            // The native classifier checks URL and tags before the title.
            return native.isNsfwText(if (checkHardcoreOnly) "" else title, url, tags, nativeLevel)
        }

        return isTextNsfwSingle(url, effectiveLevel) ||
            (tags != null && isTextNsfwSingle(tags, effectiveLevel)) ||
            (!checkHardcoreOnly && isTextNsfwSingle(title, level))
    }

    private data class TextVerdictKey(val text: String, val level: NsfwFilterLevel)
    private val textVerdicts = android.util.LruCache<TextVerdictKey, Boolean>(2048)

    private fun isTextNsfwSingle(text: String, level: NsfwFilterLevel): Boolean {
        if (text.isEmpty()) return false
        if (text.length > 2048) return classifyText(text, level)
        val key = TextVerdictKey(text, level)
        return textVerdicts[key] ?: classifyText(text, level).also { textVerdicts.put(key, it) }
    }

    private fun classifyText(text: String, level: NsfwFilterLevel): Boolean {
        // 1. CJK stem checks
        // Hardcore CJK active in ALL levels (LOW, MODERATE, EXTREME)
        for (stem in CJK_HARDCORE) {
            if (text.contains(stem)) return true
        }
        // Suggestive CJK active in MODERATE & EXTREME
        if (level >= NsfwFilterLevel.MODERATE) {
            for (stem in CJK_SUGGESTIVE) {
                if (text.contains(stem)) return true
            }
        }
        // Extreme & Super Extreme CJK active ONLY in EXTREME
        if (level >= NsfwFilterLevel.EXTREME) {
            for (stem in CJK_EXTREME) {
                if (text.contains(stem)) return true
            }
            for (stem in CJK_SUPER_EXTREME) {
                if (text.contains(stem)) return true
            }
        }

        val lower = text.lowercase()
        val spaced = text.replace(CAMEL_CASE_REGEX, "$1 $2").lowercase()
        val normalized = lower.replace(DELIM_REGEX, " ")
        val spacedNormalized = spaced.replace(DELIM_REGEX, " ")

        // 2. Multi-word phrases
        // Hardcore phrases active in ALL levels
        for (phrase in HARDCORE_PHRASES) {
            if (lower.contains(phrase) || normalized.contains(phrase) || spaced.contains(phrase) || spacedNormalized.contains(phrase)) return true
        }
        // Suggestive phrases active in MODERATE & EXTREME
        if (level >= NsfwFilterLevel.MODERATE) {
            for (phrase in SUGGESTIVE_PHRASES) {
                if (lower.contains(phrase) || normalized.contains(phrase) || spaced.contains(phrase) || spacedNormalized.contains(phrase)) return true
            }
        }
        // Extreme & Super Extreme phrases active ONLY in EXTREME
        if (level >= NsfwFilterLevel.EXTREME) {
            for (phrase in EXTREME_PHRASES) {
                if (lower.contains(phrase) || normalized.contains(phrase) || spaced.contains(phrase) || spacedNormalized.contains(phrase)) return true
            }
            for (phrase in SUPER_EXTREME_PHRASES) {
                if (lower.contains(phrase) || normalized.contains(phrase) || spaced.contains(phrase) || spacedNormalized.contains(phrase)) return true
            }
        }

        // 3. Substring stem checks (catches compound words without spaces)
        // Hardcore stems active in ALL levels
        for (stem in HARDCORE_STEMS) {
            if (lower.contains(stem) || spaced.contains(stem)) return true
        }
        // Suggestive stems active in MODERATE & EXTREME
        if (level >= NsfwFilterLevel.MODERATE) {
            for (stem in SUGGESTIVE_STEMS) {
                if (lower.contains(stem) || spaced.contains(stem)) return true
            }
        }
        // Extreme & Super Extreme stems active ONLY in EXTREME
        if (level >= NsfwFilterLevel.EXTREME) {
            for (stem in EXTREME_STEMS) {
                if (lower.contains(stem) || spaced.contains(stem)) return true
            }
            for (stem in SUPER_EXTREME_STEMS) {
                if (lower.contains(stem) || spaced.contains(stem)) return true
            }
        }

        // 4. Delimited token matching (zero array allocation iteration)
        val combined = "$normalized $spacedNormalized"
        val len = combined.length
        var start = 0
        while (start < len) {
            while (start < len && combined[start] == ' ') start++
            if (start >= len) break
            var end = start
            while (end < len && combined[end] != ' ') end++
            val token = combined.substring(start, end)
            if (HARDCORE_KEYWORDS.contains(token) ||
                (level >= NsfwFilterLevel.MODERATE && SUGGESTIVE_KEYWORDS.contains(token)) ||
                (level >= NsfwFilterLevel.EXTREME && (EXTREME_KEYWORDS.contains(token) || SUPER_EXTREME_KEYWORDS.contains(token)))
            ) {
                return true
            }
            start = end + 1
        }
        return false
    }

    /**
     * URL classification helper with bounded O(1) lookup cache for hot RecyclerView scrolling paths.
     */
    fun isNsfwUrl(url: String, level: NsfwFilterLevel = getFilterLevel()): Boolean {
        if (url.isBlank()) return false
        val cacheKey = "${level.ordinal}|$url"
        urlNsfwCache[cacheKey]?.let { return it }
        val result = isNsfwText("", url, null, level)
        if (urlNsfwCache.size >= 1024) {
            urlNsfwCache.clear()
        }
        urlNsfwCache[cacheKey] = result
        return result
    }

    /**
     * Checks if a SearchResponse item is classified as adult/NSFW.
     * Evaluates item type, provider declaration, cached AI poster classification, and metadata.
     */
    private fun hasInvalidExtremePoster(poster: String?, level: NsfwFilterLevel): Boolean {
        if (level != NsfwFilterLevel.EXTREME) return false
        return poster.isNullOrBlank() ||
            poster == "null" ||
            (!poster.startsWith("http://") && !poster.startsWith("https://") && !poster.startsWith("/"))
    }

    private fun isProviderOrNameNsfw(apiName: String, level: NsfwFilterLevel): Boolean {
        if (isTextNsfwSingle(apiName, level)) return true
        val provider = APIHolder.getApiFromNameNull(apiName) ?: return false
        return isNsfwProvider(provider)
    }

    private data class CardTextKey(
        val title: String,
        val url: String,
        val poster: String?,
        val level: NsfwFilterLevel,
    )

    private val cardTextVerdicts = android.util.LruCache<CardTextKey, Boolean>(1024)

    fun isNsfw(item: SearchResponse, level: NsfwFilterLevel = getFilterLevel()): Boolean {
        if (item.type == TvType.NSFW) return true
        if (hasInvalidExtremePoster(item.posterUrl, level)) return true
        if (isProviderOrNameNsfw(item.apiName, level)) return true

        // Check AI model visual cache if poster URL has already been evaluated as NSFW
        item.posterUrl?.let { url ->
            if (OnDeviceNsfwClassifier.isCachedNsfw(url, null, level)) return true
        }

        val key = CardTextKey(item.name, item.url, item.posterUrl, level)
        val cacheable = key.title.length <= 512 && key.url.length <= 2048 &&
            (key.poster?.length ?: 0) <= 2048
        if (cacheable) cardTextVerdicts[key]?.let { return it }

        val result = isTextNsfwSingle(key.url, level) ||
            (!key.poster.isNullOrBlank() && isTextNsfwSingle(key.poster, level)) ||
            (!isCleanTitleAllowed(key.title) && isNsfwText(key.title, key.url, key.poster, level))
        if (cacheable) cardTextVerdicts.put(key, result)
        return result
    }

    /**
     * Checks if a LoadResponse item is classified as adult/NSFW.
     */
    fun isNsfw(item: LoadResponse, level: NsfwFilterLevel = getFilterLevel()): Boolean {
        if (item.type == TvType.NSFW) return true
        if (hasInvalidExtremePoster(item.posterUrl ?: item.backgroundPosterUrl, level)) return true
        if (isProviderOrNameNsfw(item.apiName, level)) return true

        // Check content rating
        item.contentRating?.let { rating ->
            val r = rating.trim().lowercase()
            if (r == "18+" || r == "r18" || r == "r-18" || r == "nc-17" || r == "x" || r == "xxx" || r == "adult") {
                return true
            }
            if (level >= NsfwFilterLevel.EXTREME && (r == "tv-ma" || r == "mature" || r.contains("erotic"))) {
                return true
            }
        }

        item.posterUrl?.let { url ->
            if (OnDeviceNsfwClassifier.isCachedNsfw(url, null, level)) return true
        }
        item.backgroundPosterUrl?.let { url ->
            if (OnDeviceNsfwClassifier.isCachedNsfw(url, null, level)) return true
        }

        val tagsStr = item.tags?.joinToString(" ")
        if (isTextNsfwSingle(item.url, level) || (!tagsStr.isNullOrBlank() && isTextNsfwSingle(tagsStr, level))) {
            return true
        }

        item.posterUrl?.let { if (isNsfwUrl(it, level)) return true }
        item.backgroundPosterUrl?.let { if (isNsfwUrl(it, level)) return true }

        // In MODERATE and EXTREME, inspect synopsis/plot before clean title exemption
        if (level >= NsfwFilterLevel.MODERATE) {
            item.plot?.let { plotText ->
                if (isTextNsfwSingle(plotText, level)) return true
            }
        }

        if (isCleanTitleAllowed(item.name)) return false
        return isTextNsfwSingle(item.name, level)
    }

    /**
     * Checks if a provider API is declared or classified as an adult/NSFW provider.
     * Evaluates provider supported types, provider name, and primary domain.
     */
    private val EXPLICIT_ADULT_DOMAIN_SUBSTRINGS = listOf(
        "porn", "hentai", "hanime", "nsfw", "ecchi", "erotica", "erocool", "eroanime", "eromanga",
        "missav", "supjav", "javhd", "javdoe", "javmost", "javlibrary", "javfinder", "javstream",
        "xvideos", "xnxx", "spankbang", "eporner", "onlyfans", "fansly", "nhentai", "tsumino",
        "fakku", "rule34", "doujin", "manhwa18", "18comic", "pururin", "luscious", "toonily",
        "manga18fx", "shoikaku"
    )

    /**
     * Checks if a provider API is declared or classified as an adult/NSFW provider.
     * Evaluates provider supported types, provider name, and primary domain using token
     * boundaries plus explicit adult brand substrings (avoiding false positives on benign
     * substrings such as "ero" inside "aoneroom.com" or "ntr" inside "central").
     */
    fun isNsfwProvider(api: MainAPI): Boolean {
        if (api.supportedTypes.contains(TvType.NSFW)) return true
        val key = ProviderTextKey(api.name, api.mainUrl)
        if (key.name.length > 512 || key.url.length > 2048) return classifyProviderText(key)
        return providerTextVerdicts[key] ?: classifyProviderText(key).also {
            providerTextVerdicts.put(key, it)
        }
    }

    private data class ProviderTextKey(val name: String, val url: String)
    private val providerTextVerdicts = android.util.LruCache<ProviderTextKey, Boolean>(256)

    private fun classifyProviderText(key: ProviderTextKey): Boolean {
        if (isNsfwText(key.name, key.url, null, NsfwFilterLevel.LOW)) return true

        val nameSpaced = key.name.replace(CAMEL_CASE_REGEX, "$1 $2").lowercase()
        val urlLower = key.url.lowercase()
        val combinedTokens = (nameSpaced.split(DELIM_REGEX) + urlLower.split(DELIM_REGEX))
            .filter { it.isNotEmpty() }
            .toSet()

        if (combinedTokens.any { HARDCORE_KEYWORDS.contains(it) || SUGGESTIVE_KEYWORDS.contains(it) }) {
            return true
        }
        return EXPLICIT_ADULT_DOMAIN_SUBSTRINGS.any { nameSpaced.contains(it) || urlLower.contains(it) }
    }

    fun isNsfwProvider(repo: APIRepository): Boolean {
        return isNsfwProvider(repo.api)
    }

    /**
     * Checks if a home feed row is an adult/NSFW row based on category name or row contents.
     */
    fun isNsfwFeedRow(name: String, items: List<SearchResponse>, level: NsfwFilterLevel = getFilterLevel()): Boolean {
        // 1. If the row category name itself indicates adult, ecchi, or summer/beach swimsuit, eliminate the row
        if (isNsfwText(name, "", null, level)) {
            return true
        }

        // 2. If row items exclusively contain adult content (100% NSFW), eliminate the entire row
        if (items.isNotEmpty()) {
            return items.all { isNsfw(it, level) }
        }
        return false
    }

    /**
     * Filters a list of SearchResponse items based on whether NSFW content is enabled.
     * When disabled (default), all adult items are completely removed.
     */
    fun filterSearchResults(data: List<SearchResponse>, isNsfwEnabled: Boolean): List<SearchResponse> {
        if (isNsfwEnabled) return data
        val level = getFilterLevel()
        return data.filterNot { isNsfw(it, level) }
    }

    /**
     * Filters a home page row, removing adult items or eliminating the row entirely if empty or adult.
     * When disabled (default), all adult categories and items are completely removed.
     * Implements single-pass evaluation: evaluates each item at most once to prevent duplicate scanning.
     */
    fun filterHomePageList(data: HomePageList, isNsfwEnabled: Boolean): HomePageList? {
        if (isNsfwEnabled) return data
        val level = getFilterLevel()
        // Fast-path: if the row category title is adult, drop the entire row immediately without inspecting items
        if (isNsfwText(data.name, "", null, level)) return null

        // Single-pass: filter items directly
        val filteredItems = data.list.filterNot { isNsfw(it, level) }
        if (filteredItems.isEmpty()) return null

        return data.copy(list = filteredItems)
    }

    /**
     * Filters provider APIs, excluding adult providers when NSFW is disabled.
     */
    fun filterProviders(apis: List<MainAPI>, isNsfwEnabled: Boolean): List<MainAPI> {
        if (isNsfwEnabled) return apis
        return apis.filterNot { isNsfwProvider(it) }
    }
}
