# La Tiendita — Lector de Cómics Android (Kotlin + Jetpack Compose)

Proyecto Android Studio completo listo para abrir, compilar y probar en dispositivo o emulador.

## Qué podés probar apenas compilás
1. **Demo Interactiva integrada (3 páginas):**
   - **Página 1 (Portada sin diálogos):** Se ve completa; un *tap* pasa directo a la siguiente página, mientras que pellizcar con dos dedos habilita zoom libre (`1x`–`4x`).
   - **Página 2 (Composición multi-viñeta con diálogos):** Recorre viñeta por viñeta en su posición natural y hace micro-zoom contorneado (`BubbleContourExtractor`) sobre cada burbuja de diálogo.
   - **Página 3 (Burbujas pegadas + Auto-Play):** Prueba la separación geométrica de globos adosados (`BubbleSplitter`) y el avance automático calculado según la cantidad de texto (`AutoPlayDurationCalculator`).
2. **Abrir tus propios `.CBZ` / `.ZIP` reales:**
   - Tocá el **centro de la pantalla** para abrir el HUD flotante y elegí **Abrir CBZ**.
   - Lee `ComicInfo.xml` si está dentro del archivo para detectar automáticamente si el sentido es `RTL` (manga) o `LTR` (cómic).
3. **Controles en el HUD (tap en el centro):**
   - **Sentido (`LTR` / `RTL`):** Reordena viñetas y burbujas en tiempo real.
   - **Auto-Play + Velocidad (`0.75x`, `1.0x`, `1.35x`):** Avance automático según texto; si pellizcás con dos dedos se pausa solo y al tocar retoma.
   - **Ver Detección:** Superpone los contornos de viñetas (cian) y polígonos de globos (amarillo) para inspeccionar cómo está viendo la página.

## Cómo abrir en Android Studio
1. Descomprimí `La-tiendita-v4.6.zip`.
2. En Android Studio elegí **File > Open** y seleccioná la carpeta `La-tiendita-v4.6`.
3. Esperá la sincronización de Gradle y ejecutá **Run (`app`)** en tu teléfono Android.

## Siguiente paso para producción
Poné los modelos YOLOv8/YOLO11 exportados a TFLite (float32 o float16, `imgsz=640`, sin NMS) en `app/src/main/assets/`: `panel_detector.tflite` (clase `panel`) y `bubble_detector.tflite` (clase `bubble`). `MainActivity.buildDetector` los carga solos; lo que falte lo cubre el detector heurístico solo para esa etiqueta, y logcat (tags `TheHub` y `TfliteDetector`) dice qué quedó activo. Entrada admitida `[1,H,W,3]` o `[1,3,H,W]`; salida `[1,4+C,N]` o `[1,N,4+C]`. Revisá la licencia de los modelos antes de distribuir.

Contrato: entrada `[1,H,W,3]`; una salida `[1,4+C,N]` o `[1,N,4+C]`; clases en el orden de `labels` (por defecto `panel`, `bubble`). Revisá la licencia del modelo antes de distribuirlo.

## Experiencia visual (v4)
- **Popup de viñeta/globo:** al avanzar, la viñeta salta nítida con borde y el resto de la página se desenfoca y oscurece (desenfoque real en Android 12+; antes solo se oscurece). En los pasos de globo, el globo salta con halo y la viñeta queda atenuada.
- **Reducir animaciones:** botón en el HUD; la cámara salta directo y el popup aparece sin animación (útil en NXTPAPER). Se recuerda entre sesiones.
- **Progreso y salto de página:** barra fina arriba y slider en el HUD. La última página leída se guarda por cómic.

## Ajustes de lectura y detección (v4.5)
- **Globo con escala propia (estilo Seeneva):** en los pasos de globo la cámara permanece quieta encuadrando la viñeta y es el propio globo el que se agranda suavemente sobre ella.
- **Sin contornos blancos:** se eliminaron los bordes y halos blancos alrededor de viñetas y globos para una lectura limpia.
- **Filtro de mini-detecciones:** umbral de área/lado mínimo para descartar globos diminutos y filtro OCR más estricto contra onomatopeyas o glifos sueltos.

## Recorte de contorno negro y rebranding oficial (v4.6)
- **Nombre oficial:** la app pasa a llamarse **La Tiendita**.
- **Recorte con contorno de tinta:** dilatación morfológica sobre la máscara del globo y 64 rayos para capturar el trazo negro exterior completo y su forma real.
- **Mayor ampliación de globos:** escala adaptativa ampliada hasta `2.15x` dentro de la viñeta.

## Correcciones v4.7
- **Compilación:** se quitó un `val smooth` duplicado en `BubbleContourExtractor` (referenciaba `med`, que ya no existe).
- **Globo agrandado dentro de pantalla:** escala (hasta 2.15x) y desplazamiento se calculan con el área visible real; ya no se corta en los bordes.
- **Cámara guiada centrada:** viñeta y globo se centran siempre; fuera de la página se ve el fondo desenfocado.

## Soporte CBR y recorte exacto al trazo de tinta (v4.8)
- **Soporte `.CBR` y `.CBZ`:** lectura nativa de archivos RAR/RAR4/RAR5 (`.cbr`) mediante `junrar` y detección automática por firma mágica de archivo, manteniendo soporte para `ComicInfo.xml`.
- **Recorte exacto por el borde negro:** crecimiento guiado por luminosidad sobre los píxeles oscuros conectados al interior blanco del globo + trazado de contorno perimetral (Moore-Neighbor + Douglas-Peucker) sin halos ni fondo circundante.

## Selector universal, diagnóstico RAR5 y recorte al borde de tinta (v4.9)
- **Selector sin bloqueo de `.cbr`:** el selector de Android usa `*/*` y resuelve el nombre real del archivo vía `OpenableColumns.DISPLAY_NAME`, permitiendo seleccionar cualquier `.cbr` o `.cbz` desde cualquier gestor de archivos.
- **Detección RAR4 / RAR5:** identifica por cabecera si el `.cbr` es RAR4 (soportado) o RAR5 (mostrando aviso claro en pantalla).
- **Recorte exacto sin halo exterior:** `expandRatio = 0.0f`, crecimiento de tinta en 4 vecinos (`maxInkSteps <= 4`) y margen acotado para evitar fugas hacia calles blancas o globos adyacentes.

## Renderizado HD bajo demanda + Recorte orgánico v4.9 + Soporte CBZ/CBR/7Z (v5.2)
- **Recorte orgánico de precisión (base v4.9):** mantiene intacto el trazado Moore-Neighbor con cierre morfológico + dilatación exterior de 1 px (`epsilon = 0.55f`, `expandRatio = 0.0f`) y la separación de globos adosados de `BubbleSplitter`.
- **Motor `HighResRegionRenderer` (`BitmapRegionDecoder`):** al enfocar una viñeta, agrandar un globo o pellizcar libremente (`> 1.15x`), decodifica la región visible directamente desde los bytes originales (JPG/PNG/WEBP) a resolución nativa 1:1 con `FilterQuality.High` y caché LRU de doble nivel, evitando que las viñetas o textos se pixelen al hacer zoom.
- **Compatibilidad ampliada de archivos locales:** selector universal (`*/*` + `OpenableColumns.DISPLAY_NAME`) y detección por firma mágica de bytes para `.cbz`/`.zip`, `.cbr`/`.rar` (RAR4) y `.cb7`/`.7z`, con aviso claro si un `.cbr` fue empaquetado con compresión RAR5.


## Ensemble Multi-Modelo + Modo Opcional Webtoon (v6.1)
- **Ensemble Paralelo con Weighted Boxes Fusion (`EnsembleComicObjectDetector`):** Combina `panel_detector.tflite`, `manga-panel-detector-yolo26n.tflite`, `bubble_detector.tflite` y `yolo_seeneva.tflite` (`YoloV4BubbleDetector`) con ponderación adaptativa según sentido de lectura (`LTR` vs `RTL`) y supresión de duplicados sin generar pasos de cámara repetidos.
- **Modo Opcional de Lectura en Scroll Continuo (`WebtoonReaderView`):** Disponible desde el selector de vista del HUD o desde *Ajustes de lectura -> Modo de lectura -> Webtoon*. Ofrece tira vertical continua a ancho completo (`0 dp` por defecto o separación ajustable `0–24 dp`), sincronización en tiempo real con el scrubber y el progreso guardado, pinch-to-zoom (`1x–3x`), doble tap para ampliar y auto-scroll continuo.


## Correcciones de compilación y mejoras Webtoon / Estantería (v6.2)
- **Compilación limpia en GitHub Actions / Kotlin 2.0 (`assembleDebug`):**
  - Corregida secuencia de escape en `AutoPlayDurationCalculator.kt` (`Regex("\\s+")` precompilado) que provocaba `Unsupported escape sequence`.
  - Tipado explícito de `scaleSpec: AnimationSpec<Float>` y `panSpec: AnimationSpec<Offset>` en `WebtoonReaderView.kt` para resolver la inferencia genérica de `snap()` y `spring(...)`.
- **Modo Webtoon refinado:** Restablecimiento automático del zoom libre al saltar de página desde el scrubber o cambiar de cómic, paneo horizontal sin fricción con el scroll vertical del `LazyColumn`, e indicador flotante interactivo de velocidad cuando el auto-scroll está activo con el HUD oculto.
- **Estantería con búsqueda rápida:** Filtro instantáneo por título o formato cuando la colección supera los 4 títulos.

## Inmersión (estilo motion manga)
- **Fondo adaptativo:** el fondo hace crossfade a negro/blanco según la luminancia (mediana) del perímetro de la viñeta activa.
- **Desenfoque por GPU cacheado:** el `RenderEffect` se crea una vez y solo se anima el alpha (sin recalcular el blur por frame).
- **Micro-paneo:** viñetas > 2:1 sin globos se acercan y se deslizan desde el punto de entrada de lectura (RTL: derecha) al extremo opuesto.
- **Sin distracciones:** barras del sistema e indicadores de progreso ocultos mientras se avanza (se ven con el HUD).
- **Muestreo nativo:** regiones de hasta ~2 MP (globos) se decodifican con `inSampleSize = 1`.
- Todo se desactiva con "Modo inmersivo" en los ajustes (los comportamientos no encajan igual en todos los cómics).

## Posproceso y tests
- `LocalPageVisionAnalyzer.refineDetections` usa `ComicDetectionRefiner` y `SilentPanelBubbleRescuer` (con respaldo a las detecciones originales si fallan).
- `ReadingOrderSorter`: globos por IoA (>= 60% = pertenencia) y degradación a página completa en composiciones conflictivas.
- Tests: `ReadingOrderSorterTest` (JVM pura) y `ComicDetectionRefinerTest` (Robolectric por `RectF`). Se ejecutan con `./gradlew testDebugUnitTest`.


## Estabilidad y memoria (v6.3)
- **Cierres a mitad de lectura:** causa más probable, presión de memoria (páginas de hasta 3000 px, caché Webtoon de 7 páginas sin tope en bytes, prefetch que no capturaba `OutOfMemoryError`).
  - Lado máximo de la página base según el heap (1800/2200/2600 px); el detalle lo aporta el render HD por regiones.
  - Caché Webtoon limitada por bytes y liberada al salir de ese modo; parches HD limitados a ~4,5 MP y a 24–32 MB de caché.
  - Un solo análisis de visión a la vez (la página actual y el prefetch ya no duplican la inferencia); si el análisis falla la página se lee completa en vez de cerrar la app.
  - `onTrimMemory` suelta cachés ante presión del sistema; `largeHeap` activado.
  - Si aun así hay un cierre, la traza se guarda y se muestra en el próximo arranque (`last_crash.txt`).
- **`manga-panel-detector-yolo26n.tflite`:** su salida es end-to-end `[1,300,6]`; antes se decodificaba como `[1,N,4+C]` y generaba cajas erróneas. Ahora hay decodificador propio.
- **Micro-paneo continuo:** el deslizamiento es un cambio de objetivo de cámara (sin salto al pasar de paso) y el parche HD se pide a la resolución real mostrada (hasta 4,5x).
- **Splitter de calles ~4x más rápido** (paso por columnas/filas según ancho mínimo de calle).
- Eliminado el asset duplicado `manga-panel-detector-yolo26n.tflite#U00e7` (2,8 MB).

- **Release:** ícono adaptativo (con versión monocromática), reglas R8 para junrar/commons-compress/7-Zip, `THIRD_PARTY_NOTICES.md`.
- **Robustez del análisis:** el contorno de globo y el OCR ya no pueden tumbar la página (recorte protegido, máximo 2 OCR simultáneos).
