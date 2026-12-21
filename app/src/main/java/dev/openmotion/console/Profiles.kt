package dev.openmotion.console

import android.content.Context

/**
 * The people who play on this device: a fixed set of renamable names, and who is currently player 1
 * and player 2. Kept on the device only. Used under the shell's lock.
 */
class Profiles(context: Context) {
    private val prefs = context.getSharedPreferences("profiles", Context.MODE_PRIVATE)
    private val names = Array(DEFAULT_NAMES.size) { prefs.getString("name_$it", null) ?: DEFAULT_NAMES[it] }
    private val picked = IntArray(MoveNetTracker.MAX_PLAYERS) { prefs.getInt("slot_$it", it).mod(names.size) }

    init {
        if (picked.distinct().size < picked.size) for (i in picked.indices) picked[i] = i
    }

    fun name(slot: Int): String = names[picked[slot]]

    /** Next or previous person for [slot], skipping whoever holds another slot. */
    fun cycle(slot: Int, direction: Int) {
        do {
            picked[slot] = (picked[slot] + direction).mod(names.size)
        } while (picked.indices.any { it != slot && picked[it] == picked[slot] })
        prefs.edit().putInt("slot_$slot", picked[slot]).apply()
    }

    /** Renames whoever holds [slot]; a blank name restores the default. */
    fun rename(slot: Int, name: String) {
        val who = picked[slot]
        names[who] = name.trim().take(MAX_NAME).ifEmpty { DEFAULT_NAMES[who] }
        prefs.edit().putString("name_$who", names[who]).apply()
    }

    companion object {
        const val MAX_NAME = 8
        private val DEFAULT_NAMES = arrayOf("Ace", "Blaze", "Comet", "Dash", "Echo", "Frost")
    }
}
