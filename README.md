# The Hub — Maqueta Funcional Android (Kotlin + Jetpack Compose)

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
1. Descomprimí `the_hub_android_prototype.zip`.
2. En Android Studio elegí **File > Open** y seleccioná la carpeta `TheHubPrototype`.
3. Esperá la sincronización de Gradle y ejecutá **Run (`app`)** en tu teléfono Android.

## Siguiente paso para producción
Poné un modelo YOLOv8/YOLO11 exportado a TFLite (`yolo export model=best.pt format=tflite imgsz=640`, float32) en `app/src/main/assets/comic_detector.tflite`. `TfliteComicObjectDetector` lo carga solo; si falta o no cumple el contrato, la app vuelve al detector heurístico y lo avisa en logcat (tags `TheHub` y `TfliteDetector`, que también imprime las shapes reales del modelo).

Contrato: entrada `[1,H,W,3]`; una salida `[1,4+C,N]` o `[1,N,4+C]`; clases en el orden de `labels` (por defecto `panel`, `bubble`). Revisá la licencia del modelo antes de distribuirlo.
