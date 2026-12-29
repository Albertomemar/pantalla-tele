# Pantalla a la tele

App Android que muestra en la tele, en tiempo real, la pantalla y el sonido del móvil por WiFi.

## Sacar el APK
**Android Studio:** File > Open, elige esta carpeta, espera a que sincronice y pulsa Build > Build APK(s).
Queda en `app/build/outputs/apk/debug/app-debug.apk`.

**GitHub:** sube la carpeta completa a un repositorio (incluida `.github`). En la pestaña Actions, abre
"Crear APK" y descarga `PantallaTele`.

## Uso
1. Móvil y tele en la misma WiFi. Pulsa Empezar y acepta compartir la pantalla.
2. Abre en el navegador de la tele la dirección que muestra el móvil.
3. Acepta la tele en el móvil y pulsa OK en el mando para activar el sonido.

Si la tele no soporta el vídeo, cambia sola a un modo compatible sin sonido (también en `/#simple`).

## Límites
- Netflix, Prime Video y similares se ven en negro: protegen su contenido.
- El sonido necesita Android 10 o superior, y cada app puede impedir que se capture.
- La emisión va sin cifrar por tu red local. Úsala en una WiFi de confianza.
