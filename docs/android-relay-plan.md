# Relé Android: un dongle USB HID hacia un PC por Bluetooth

Encargo del 2026-12-22. App Android **autónoma** (sin hub ni red): lee el dongle USB de un trackball o ratón enchufado al teléfono y se presenta a un PC como un teclado/ratón Bluetooth. Teléfono de referencia: Galaxy S25 Ultra sin root; dongle, ELECOM Bitra; PC, el Mac. Decisiones: [ADR 0035](adr/0035-rele-android.md).

Desarrollo: OpenCode con Qwen4 35B local (`splash-qwen`), por tareas pequeñas; Claude escribe los encargos, revisa y comprueba. Worktree `~/Projects/virtual-KVM-android`, rama `android-bt-relay`.

## Comprobado antes de empezar

- El usuario probó en el S25 una app de Play Store que usa `BluetoothHidDevice`: el Mac la empareja y el puntero se mueve.
- **AOSP (android16-release), `UsbHostManager`:** Android oculta a las apps un dispositivo USB solo si **todas** sus interfaces son HID con subclase *boot*. El dongle ELECOM tiene tres (ratón, multimedia, fabricante), así que debería verse. **Un ratón con una sola interfaz boot no se verá**, y no hay arreglo sin root.
- **AOSP, `HidDeviceService`:** da de baja la app cuando su importancia baja de `IMPORTANCE_VISIBLE`. Un servicio en primer plano está por encima del corte, así que funciona con la pantalla apagada.

## Estructura (`android/`)

- `relay-core`: Kotlin puro, sin Android. Fusión de descriptores (reglas del ADR 0033 de la rama `fase7`) y estado del PC vinculado. Se prueba con `src/test/resources/merge-golden.txt`, generado desde el Rust ya probado (`crates/bridge-core`, rama `fase7`).
- `app`: USB, Bluetooth, servicio y pantalla. Sin dependencias externas ni AndroidX: `minSdk 31`, `targetSdk 36`.

## Tareas

| | Contenido | Comprobación |
|---|---|---|
| T1 | `relay-core`: items HID, `MergedDescriptor` | vectores de referencia |
| T2 | `relay-core`: `HostTracker` (PC vinculado, reconexión, reemparejar) | tests unitarios |
| T3 | `app`: `UsbHidSource` | compila; hardware |
| T4 | `app`: `BtHidDevice` y `RelayService` | compila; hardware |
| T5 | `app`: `MainActivity` | compila; hardware |
| T6 | Pruebas en el S25 con el Bitra y el Mac; medir tasa | usuario |

## Pruebas en hardware

1. El dongle aparece en la app con sus interfaces y descriptores.
2. Emparejar el Mac (antes, **olvidar el S25 en el Mac**: guarda el descriptor de la app de Play Store).
3. Puntero, botones, rueda, botones extra.
4. Pantalla apagada y app en segundo plano durante 10 minutos.
5. Suspender y despertar el Mac: reconecta sola.
6. Desenchufar y enchufar el dongle.
7. Con un hub USB-C con carga: el teléfono carga mientras tanto.
