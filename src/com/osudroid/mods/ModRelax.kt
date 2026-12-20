package com.osudroid.mods

import com.osudroid.utils.isInstanceOfAny

/**
 * Represents the Relax mod.
 */
class ModRelax : Mod() {
    override val name = "Relax"
    override val acronym = "RX"
    override val description = "You don't need to tap. Give your tapping fingers a break from the heat of things."
    override val type = ModType.Automation
    override val isRanked = true

    override fun isCompatibleWith(other: Mod) =
        !other.isInstanceOfAny(
            ModAutoplay::class,
            ModAutopilot::class
        ) && super.isCompatibleWith(other)
}