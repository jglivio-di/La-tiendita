package com.thehub.reader.model

/**
 * Patrón Iterator (GoF Cap. 5):
 * Encapsula el recorrido bidireccional y los saltos directos sobre la secuencia de [CameraStep]
 * de una página, manteniendo el índice acotado y desacoplando al ViewModel de la aritmética
 * de índices.
 */
class CameraStepIterator(
    private var steps: List<CameraStep> = listOf(CameraStep.FullPage),
    initialIndex: Int = 0
) {
    var currentIndex: Int = initialIndex.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
        private set

    val allSteps: List<CameraStep>
        get() = steps

    val size: Int
        get() = steps.size

    val currentStep: CameraStep
        get() = steps.getOrElse(currentIndex) { CameraStep.FullPage }

    fun hasNext(): Boolean = currentIndex + 1 < steps.size

    fun hasPrevious(): Boolean = currentIndex - 1 >= 0

    fun next(): CameraStep? {
        if (!hasNext()) return null
        currentIndex++
        return currentStep
    }

    fun previous(): CameraStep? {
        if (!hasPrevious()) return null
        currentIndex--
        return currentStep
    }

    fun jumpTo(index: Int): CameraStep {
        currentIndex = index.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
        return currentStep
    }

    fun replaceSteps(
        newSteps: List<CameraStep>,
        preserveIndex: Boolean = true,
        startAtLast: Boolean = false
    ): CameraStep {
        steps = newSteps.ifEmpty { listOf(CameraStep.FullPage) }
        currentIndex = when {
            startAtLast -> (steps.size - 1).coerceAtLeast(0)
            preserveIndex -> currentIndex.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
            else -> 0
        }
        return currentStep
    }
}
