package com.music.bitchord.desktop

/**
 * Fork: non-main builds must be recognisable at a glance.
 * The branch is baked in at build time (`-Dbitchord.branch`, from
 * GITHUB_REF_NAME in CI or the checked-out git branch locally).
 * `main` stays plain; anything else labels itself, e.g. the test
 * branch shows @test. When the branch is unknown, a test/local
 * version suffix still earns the @test label.
 */
internal object DesktopBuildChannel {
    val version: String = System.getProperty("bitchord.version").orEmpty()
    val branch: String = System.getProperty("bitchord.branch").orEmpty().trim()

    /** Red label next to the wordmark, or null on main. */
    val label: String? = when {
        branch.isNotEmpty() && !branch.equals("main", ignoreCase = true) ->
            "@$branch"
        branch.isEmpty() && (
            version.contains("-test", ignoreCase = true) ||
                version.contains("-local", ignoreCase = true) ||
                version.contains("-beta", ignoreCase = true) ||
                version.startsWith("dev", ignoreCase = true)
            ) -> "@test"
        else -> null
    }

    val isTestBuild: Boolean = label != null

    /** Window title: non-main builds carry the label, main stays plain. */
    val windowTitle: String = label?.let { "BitChord $it" } ?: "BitChord"
}
