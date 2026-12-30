// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

/**
 * The plain choices the settings pages offer (2026-11-04 reorganisation: "quite cluttered"), each one a bundle of
 * the config keys the bridge already reads. Nothing here adds a key: every choice is written as the settings it stands for,
 * so an older build, the quick panel and the bridge all read the same file as before.
 */
object RefreshStyle {
    /** One refresh choice: the waveform mode and the Adaptive Refresh goal it sets. [anyGoal] matches whatever goal is set. */
    data class Choice(val key: String, val title: String, val mode: Mode, val goal: String, val alsoModes: Set<Mode> = emptySet(), val anyGoal: Boolean = false)

    val device = listOf(
        Choice("auto", "Auto", Mode.FAST, "auto"),
        Choice("fast", "Fast", Mode.A2, "speed"),
        Choice("quality", "Quality", Mode.QUALITY, "quality"),
        // redraws only when things stop: the goal matters little there, so any reads as this choice
        Choice("calm", "Page by page", Mode.REGAL, "quality", setOf(Mode.READING), anyGoal = true),
    )

    /** An app's choices: the reading screen's treatment for page by page, and the browser's own. */
    val app = device.map { if (it.key == "calm") it.copy(mode = Mode.READING, alsoModes = setOf(Mode.REGAL)) else it } +
        Choice("web", "Web", Mode.WEB, "auto", anyGoal = true)

    const val AS_DEVICE = ""

    private fun matches(ch: Choice, mode: Mode, goal: String) = (mode == ch.mode || mode in ch.alsoModes) && (ch.anyGoal || goal == ch.goal)

    /** The choice [pkg] is on: [AS_DEVICE] for an app with nothing of its own, null when the settings match no choice. */
    fun current(c: Config, pkg: String): String? {
        if (pkg == "*") return device.firstOrNull { matches(it, c.mode, c.adaptive) }?.key
        val own = c.apps.any { it.pkg == pkg } || c.adaptiveApps.containsKey(pkg)
        if (!own && pkg != READER_PKG) return AS_DEVICE
        val goal = c.adaptiveApps[pkg] ?: c.adaptive
        return app.firstOrNull { matches(it, c.scope(pkg).mode, goal) }?.key
    }

    fun apply(c: Config, pkg: String, key: String): Config {
        if (pkg == "*") { val ch = device.first { it.key == key }; return c.copy(mode = ch.mode, adaptive = ch.goal) }
        if (key == AS_DEVICE) return c.copy(apps = c.apps.filterNot { it.pkg == pkg }, adaptiveApps = c.adaptiveApps - pkg)
        val ch = app.first { it.key == key }
        return c.withScopeMode(pkg, ch.mode).copy(adaptiveApps = c.adaptiveApps + (pkg to ch.goal))
    }

    /** The goal that goes with a mode a style sets, so applying a style lands on a refresh choice and not on "custom". */
    fun goalFor(mode: Mode): String = (device + app).firstOrNull { it.mode == mode }?.goal ?: "auto"

    fun title(c: Config, pkg: String): String = when {
        c.fullEvery == -1 && pkg == "*" -> "Manual"
        else -> when (val k = current(c, pkg)) { null -> "Custom"; AS_DEVICE -> "As device"; else -> (device + app).first { it.key == k }.title }
    }
}

/** A style (preset or saved) applied with the refresh goal that goes with its mode. */
fun Config.applyStyle(pkg: String, p: Profile): Config {
    // the stock refresh profile (2026-12-12): a style is its appearance only; the refresh is the 4.3.1 mode's, never rewritten here
    if (!refreshExperimental) return withScopeEnh(pkg, p.enh, p.invert, p.weight).copy(presetOf = presetOf + (pkg to p.name))
    val c = applyProfile(pkg, p); val goal = RefreshStyle.goalFor(p.mode)
    return if (pkg == "*") c.copy(adaptive = goal) else c.copy(adaptiveApps = c.adaptiveApps + (pkg to goal))
}

/**
 * Text weight with Android's high-contrast text as its strongest step (Max), on the device only: high-contrast text is one
 * setting for the whole device, so an app's weight stops at Bold.
 */
object TextWeight {
    const val MAX = "max"
    fun options(pkg: String) = if (pkg == "*") listOf("-1" to "Regular", "150" to "Medium", "300" to "Bold", MAX to "Max")
        else listOf("-1" to "As device", "150" to "Medium", "300" to "Bold")
    fun current(c: Config, pkg: String): String {
        val w = c.scope(pkg).weight
        if (pkg == "*") return if (c.highContrast) MAX else if (w < 0) "-1" else w.toString()
        return if (w < 0) "-1" else w.toString()
    }
    fun apply(c: Config, pkg: String, key: String): Config {
        if (pkg != "*") return c.withScopeEnh(pkg, weight = key.toInt())
        return if (key == MAX) c.withScopeEnh("*", weight = 300).copy(highContrast = true)
        else c.withScopeEnh("*", weight = key.toInt()).copy(highContrast = false)
    }
}

/** The button mappings offered as one tap: all five slots at once. */
object ButtonSets {
    data class Mapping(val key: String, val title: String, val map: Map<String, String>)
    val all = listOf(
        Mapping("volume", "Volume", BtnActions.defaults),
        Mapping("pages", "Page turn", BtnActions.reading),
        Mapping("scroll", "Scroll", mapOf("ut" to "scroll_up", "lt" to "scroll_down", "uh" to "refresh", "lh" to "quick_adjust", "both" to "touch_lock")),
    )
    /** The set [pkg]'s buttons are on, or null when they are mapped one by one. */
    fun current(c: Config, pkg: String): Mapping? = all.firstOrNull { s -> BtnActions.slots.all { (slot, _) -> c.btnAction(pkg, slot) == s.map[slot] } }
    fun apply(c: Config, pkg: String, s: Mapping): Config {
        val rest = c.btnRules.filterNot { it.scope == pkg }
        // the device on Volume is the stock mapping, kept as no lines at all
        if (pkg == "*" && s.key == "volume") return c.copy(btnRules = rest)
        return c.copy(btnRules = rest + s.map.map { (slot, action) -> BtnRule(pkg, slot, action) })
    }
}

/** One line of the bridge's button log in the screen's words: "lower tap -> scroll_down : scroll gesture down (...)" is "Lower tap: Scroll down". */
fun friendlyBtnLine(raw: String): String {
    val line = raw.trim()
    val press = Regex("^(upper|lower|both)\\s*(tap|hold|held)?\\s*->\\s*(.+)$").find(line)
    if (press != null) {
        val (who, how, what) = press.destructured
        val name = (who.replaceFirstChar { it.uppercase() } + if (how.isNotEmpty()) " $how" else "")
        val key = what.substringBefore(' ').substringBefore(':').trim()
        val action = when {
            what.startsWith("volume panel") -> "Volume panel"
            BtnActions.label(key) != key -> BtnActions.label(key)
            else -> what.substringBefore(" : ").replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
        return "$name: $action"
    }
    Regex("^(upper|lower|both): pressed while asleep.*$").find(line)?.let { return it.groupValues[1].replaceFirstChar { c -> c.uppercase() } + ": ignored while asleep" }
    return line.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** Times and lengths as the pages show them: seconds, and inches on this 300 dpi panel. */
object Units {
    fun seconds(ms: Int): String = if (ms % 100 == 0) "%.1f s".format(ms / 1000f) else "%.2f s".format(ms / 1000f)
    fun inches(px: Int): String = if (px == 0) "none" else "%.2f in".format(px / 300f)
}

/** The apps with settings of their own, of any kind. */
fun Config.ownScopes(): Set<String> = (stockApps.keys.toList() + apps.map { it.pkg } + enhRules.map { it.pkg } + btnRules.map { it.scope } + scrollApps.keys + adaptiveApps.keys + lightApps.keys + dragSettleApps)
    .filter { it != "*" && it != "NotificationShade" }.toSet()

/** The one stock mode of every app without its own, or null while system apps and other apps have different ones. */
fun Config.stockForAll(): StockMode? = stockOther.takeIf { it == stockSystem }
/** [m] for every app without its own. The home app's own rule goes: the Quick Panel used to write it over the home screen. */
fun Config.withStockForAll(m: StockMode, home: String?): Config =
    copy(stockSystem = m, stockOther = m, stockApps = if (home == null) stockApps else stockApps - home)
