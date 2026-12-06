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

## v6: páginas dobles, posición exacta, swipe y CBT
- **Páginas dobles:** las páginas apaisadas (ancho > 1,2 x alto) se dividen en mitades; cada mitad se lee entera y en el orden de la dirección (RTL: primero la derecha). Botón en el HUD para desactivar.
- **Retomar página + paso exacto:** se guarda el paso dentro de la página. Con la caché de análisis los pasos reabren idénticos.
- **Swipe lateral:** cambia de página (LTR: izquierda = siguiente; RTL: derecha = siguiente). **Vistazo:** mantener presionado muestra la página completa; al soltar vuelve al paso.
- **.CBT (tar):** lectura directa por offsets. **Caché por archivo:** la copia local se reutiliza (2 más recientes) y el análisis (viñetas, globos, OCR) se guarda en disco por cómic; subir `AnalysisCache.VERSION` si cambian modelos o detección.
- **Globos al enfocar una viñeta:** la cámara y el recorte ahora incluyen los globos que sobresalen de la viñeta.
