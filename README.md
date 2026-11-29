# Mover para USB (Android TV)

App para Android TV (testada para Sony BRAVIA XR-65A80J, Android TV 12) que move apps da memória interna para uma pen USB formatada como armazenamento do dispositivo.

Como o Android não deixa apps normais mover outras apps, a app liga-se ao ADB da própria TV (127.0.0.1:5555) e usa `pm move-package`.

Requisitos: Opções de programador › Depuração USB ativa. O APK é compilado pelo GitHub Actions (artefacto `MoverUSB-apk`).
