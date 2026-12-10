> **Nota:** esta guía ya está integrada (`LocalPageVisionAnalyzer.refineDetections`). Se conserva solo como referencia.

# Integración en La Tiendita — Postprocesamiento Espacial y Rescate de Diálogos

Este paquete contiene los módulos de posprocesamiento diseñados para corregir:
1. **Cartelas y pensamientos en recuadros rectangulares** que el detector etiqueta como `panel` y la supresión anidada (`0.85f`) descartaba.
2. **Recortes parciales de viñeta** donde el dibujo queda separado de globos flotantes en zonas blancas o partido por líneas internas sin calle (*gutter*).
3. **Recortes vacíos** de franjas estrechas sin diálogo.
4. **Pensamientos breves** descartados por umbral de confianza o longitud OCR en viñetas sin otros globos.

---

## Archivos incluidos

- `app/src/main/java/com/latiendita/vision/postprocess/ComicDetectionRefiner.kt`
- `app/src/main/java/com/latiendita/vision/postprocess/SilentPanelBubbleRescuer.kt`
- `app/src/test/java/com/latiendita/vision/postprocess/ComicDetectionRefinerTest.kt`

> **Nota sobre el `package`:** Si tu módulo mantiene el namespace original del repositorio (por ejemplo `com.thehub...`), ajustá la primera línea `package ...` de los tres archivos e importalos en `LocalPageVisionAnalyzer.kt`.

---

## Cómo conectarlo en `LocalPageVisionAnalyzer.kt`

1. **Conservar detecciones crudas desde confianza `0.25f`** tras `EnsembleComicObjectDetector` (antes de la antigua supresión anidada y antes del filtrado estricto de `0.45f`).
2. **Ejecutar el refinador espacial** pasando el ancho/alto de la página y la dirección de lectura (`isRtl`):

```kotlin
val rawBoxes = ensembleDetections.map { det ->
    DetectionBox(
        rect = RectF(det.boundingBox),
        label = det.label, // "panel" o "bubble"
        score = det.confidence
    )
}

// Filtrado base para la primera pasada (mantiene candidatos con score >= 0.45f)
val primaryCandidates = rawBoxes.filter { it.score >= 0.45f }

val spatiallyRefined = ComicDetectionRefiner.refine(
    wbfDetections = primaryCandidates,
    pageWidth = pageBitmap.width.toFloat(),
    pageHeight = pageBitmap.height.toFloat(),
    isRtl = isMangaRtl
)

// Segunda pasada selectiva solo sobre viñetas que quedaron con 0 globos
val finalDetections = SilentPanelBubbleRescuer.rescueSuspend(
    refined = spatiallyRefined,
    rawPreFilterDetections = rawBoxes,
    runOcrOnCrop = { cropRect ->
        extractTextWithMlKit(pageBitmap, cropRect)
    }
)
```

3. **Pasar `finalDetections.panels` y `finalDetections.bubbles`** a tu planificador jerárquico de pasos de cámara y trazado de contornos orgánicos (Moore-Neighbor).

---

## Mensaje de commit sugerido

```text
feat(vision): add spatial detection refiner and silent-panel bubble rescue
```
