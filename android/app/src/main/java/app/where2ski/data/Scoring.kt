package app.where2ski.data

enum class Mode(val key: String, val label: String) {
    FREERIDE("freeride", "Freeride"),
    PISTE("piste", "Piste");

    companion object {
        fun fromKey(key: String?): Mode = entries.firstOrNull { it.key == key } ?: FREERIDE
    }
}

/** Weighted score from the factor values shipped in latest.json; mirrors the pipeline formula. */
object Scoring {
    val factorKeys = listOf(
        "fresh_snow", "snow_quality", "avalanche", "sun_vis", "wind", "temperature", "base", "travel", "crowd",
        "roads",
    )

    val labels = mapOf(
        "fresh_snow" to "Fresh snow",
        "snow_quality" to "Snow quality",
        "avalanche" to "Avalanche safety",
        "sun_vis" to "Sun & visibility",
        "wind" to "Wind",
        "temperature" to "Temperature",
        "base" to "Base depth",
        "travel" to "Travel time",
        "crowd" to "Crowds",
        "roads" to "Roads on the way",
    )

    val defaultWeights: Map<Mode, Map<String, Double>> = mapOf(
        Mode.FREERIDE to mapOf(
            "fresh_snow" to 25.0, "snow_quality" to 25.0, "avalanche" to 20.0, "sun_vis" to 10.0,
            "wind" to 5.0, "temperature" to 5.0, "base" to 5.0, "travel" to 5.0, "crowd" to 5.0, "roads" to 5.0,
        ),
        Mode.PISTE to mapOf(
            "fresh_snow" to 15.0, "snow_quality" to 15.0, "avalanche" to 0.0, "sun_vis" to 30.0,
            "wind" to 10.0, "temperature" to 10.0, "base" to 10.0, "travel" to 5.0, "crowd" to 5.0, "roads" to 5.0,
        ),
    )

    fun factorValue(mode: Mode, day: DayConditions, key: String): Double? {
        val fkey = if (key == "snow_quality") "snow_quality_${mode.key}" else key
        return day.factors[fkey]
    }

    /**
     * Blockers that apply for this user. With [minBaseCm] null the pipeline's base-depth rule stands;
     * otherwise it is replaced by the user's threshold (0 = no minimum). Glaciers are exempt: their piste
     * base is ice, and off-piste there has its own safety rule that is never overridden.
     */
    fun effectiveBlockers(mode: Mode, day: DayConditions, glacier: Boolean = false, minBaseCm: Int? = null): List<String> =
        blockerEntries(mode, day, glacier, minBaseCm).map { it.second }

    /** (kind, text) of each blocker that applies; kind is season, base, glacier, avalanche, rain or other. */
    fun blockerEntries(
        mode: Mode,
        day: DayConditions,
        glacier: Boolean = false,
        minBaseCm: Int? = null,
    ): List<Pair<String, String>> {
        val texts = day.blockers[mode.key].orEmpty()
        val kinds = day.blockerKinds[mode.key]
        val entries = texts.mapIndexed { i, t ->
            (kinds?.getOrNull(i) ?: if (t.startsWith("base too thin")) "base" else "other") to t
        }
        if (minBaseCm == null) return entries
        val kept = entries.filter { it.first != "base" }
        val hs = day.snow.hs
        return if (!glacier && minBaseCm > 0 && hs != null && hs < minBaseCm) {
            kept + ("base" to "base too thin (${hs.toInt()} cm, your minimum $minBaseCm cm)")
        } else kept
    }

    fun score(
        mode: Mode,
        day: DayConditions,
        weights: Map<String, Double>,
        glacier: Boolean = false,
        minBaseCm: Int? = null,
    ): Double {
        if (effectiveBlockers(mode, day, glacier, minBaseCm).isNotEmpty()) return 0.0
        var total = 0.0
        var wsum = 0.0
        for ((key, w) in weights) {
            if (w <= 0.0) continue
            val v = factorValue(mode, day, key) ?: continue
            total += w * v
            wsum += w
        }
        val raw = if (wsum > 0.0) 100.0 * total / wsum else 0.0
        // a few lifts only: same discount as the pipeline (config.LIMITED_OPENING_PISTE)
        return if (mode == Mode.PISTE && day.limitedOpening) raw * LIMITED_OPENING_PISTE else raw
    }

    const val LIMITED_OPENING_PISTE = 0.6
}

data class RankedResort(val resort: ResortConditions, val day: DayConditions, val score: Double)

fun rank(
    latest: Latest,
    dayIndex: Int,
    mode: Mode,
    weights: Map<String, Double>,
    passFilter: Set<String>,
    maxTravelMin: Int,
    minBaseCm: Int? = null,
    sort: SortOrder = SortOrder.SCORE,
): List<RankedResort> {
    val date = latest.days.getOrNull(dayIndex) ?: return emptyList()
    val items = latest.resorts.asSequence()
        .filter { it.error == null }
        .filter { passFilter.isEmpty() || it.passes.any { p -> p in passFilter } }
        .filter { maxTravelMin <= 0 || (it.travelMin ?: 0) <= maxTravelMin }
        .mapNotNull { r ->
            val day = r.days.firstOrNull { it.date == date } ?: return@mapNotNull null
            RankedResort(r, day, Scoring.score(mode, day, weights, r.glacier, minBaseCm))
        }
        .toList()
    return items.sortedWith(sort.comparator<RankedResort>({ it.resort }))
}

/** Order of resort lists. Equal scores fall back to west-to-east, so closed resorts do not appear at random. */
enum class SortOrder(val key: String, val label: String) {
    SCORE("score", "Score"),
    WEST_EAST("west_east", "West to east"),
    NAME("name", "A–Z");

    fun <T> comparator(resortOf: (T) -> ResortConditions, scoreOf: ((T) -> Double)? = null): Comparator<T> {
        val westEast = compareBy<T> { resortOf(it).lon }.thenBy { resortOf(it).name }
        val byName = compareBy<T> { resortOf(it).name.lowercase() }
        return when (this) {
            NAME -> byName
            WEST_EAST -> westEast
            SCORE -> compareByDescending<T> { (scoreOf ?: { t -> (t as? RankedResort)?.score ?: 0.0 })(it) }
                .then(westEast)
        }
    }

    companion object {
        fun fromKey(key: String?): SortOrder = entries.firstOrNull { it.key == key } ?: SCORE
    }
}

fun rank(latest: Latest, dayIndex: Int, settings: UserSettings): List<RankedResort> = rank(
    latest, dayIndex, settings.mode, settings.currentWeights, settings.passFilter, settings.maxTravelMin,
    settings.minBaseFor(settings.mode), settings.sortOrder,
)
