# Modelos LiteRT requeridos

Coloca en esta carpeta:

1. `denoise.tflite`  — denoising (entrada/salida NHWC float32, 3 canales,
   mismo H/W de entrada y salida). Recomendado: NAFNet o DnCNN exportado a
   TFLite y cuantizado int8 para NPU.
2. `superres.tflite` — super-resolución x2/x4 (entrada [1,H,W,3] float32,
   salida [1,4H,4W,3]).

Si no están presentes, `NativeEngine` registra un warning y la app captura
igual: el motor nativo hace alineación + fusión + tone mapping y el
comparador muestra el resultado sin la etapa neuronal.
