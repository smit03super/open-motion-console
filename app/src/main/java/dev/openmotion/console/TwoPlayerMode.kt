package dev.openmotion.console

/** How two players share the processors. Everything but [AUTO] is fixed, so the choices can be compared by playing. */
enum class TwoPlayerMode(val label: String) {
    /** Measured on this device, and players take turns when tracking is too heavy. */
    AUTO("Auto"),
    /** Player 1 on the GPU and player 2 on the CPU, at the same time. */
    SPLIT("GPU + CPU"),
    /** One model on the GPU, run for each player every frame. */
    SHARED("GPU only"),
    /** One model on the GPU, run for one player per frame. */
    ALTERNATE("GPU, taking turns");

    /** The fixed modes need the GPU even where the CPU measured faster; an explicit choice still wins. */
    fun processor(chosen: Processor): Processor = if (this != AUTO && chosen == Processor.AUTO) Processor.GPU else chosen

    /** Whether to load a second engine; [measured] is this device's saved benchmark result, if any. */
    fun wantsSecondEngine(measured: Boolean?): Boolean = this == SPLIT || (this == AUTO && measured != false)

    fun takeTurns(tooHeavy: Boolean): Boolean = this == ALTERNATE || (this == AUTO && tooHeavy)
}
