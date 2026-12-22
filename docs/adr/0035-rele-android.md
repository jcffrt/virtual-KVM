# ADR 0035 — Relé Android: dongle USB HID hacia un PC por Bluetooth

- Estado: aceptada (2026-12-22), pendiente de las pruebas en hardware. Plan: [android-relay-plan.md](../android-relay-plan.md).

## Contexto

Se quiere usar un trackball con dongle USB en un Mac sin puerto libre ni hub cerca, con el teléfono de puente. Android 9+ permite a una app presentarse como periférico HID Bluetooth (`BluetoothHidDevice`) y leer dispositivos USB (`UsbManager`), las dos cosas sin root.

## Decisión

- **App autónoma**: no habla con el hub. Ser un puente de RawKVM (protocolo 11, rama `fase7`) queda para otra versión.
- **Informes crudos**, como en el resto de RawKVM: se publica el descriptor real del dongle y se reenvían sus informes, sin interpretarlos.
- **Fusión de descriptores reimplementada en Kotlin** con las reglas del ADR 0033 de la rama `fase7`, no por FFI: son unas 200 líneas y evita el NDK. La equivalencia con el Rust se comprueba con vectores generados desde él.
- **`relay-core` sin Android**, para probarlo en la JVM.
- **Un PC a la vez.** Se adopta el que se empareja mientras la ventana de emparejamiento está abierta; así unos auriculares emparejados en otro momento no se toman por el PC.
- **Volver a emparejar** si cambia el descriptor (otro dongle): macOS y Windows guardan el del emparejamiento. Mientras tanto no se envía entrada.
- **Olvidar el PC** borra el vínculo en la app. El de Android lo quita el usuario en Ajustes: no hay API pública para hacerlo.
- **Servicio en primer plano** de tipo `connectedDevice`: sin él, Android da de baja el perfil HID al salir de la app.
- **Sin AndroidX ni dependencias**: la pantalla es mínima.

## Consecuencias

- Mientras la app está registrada, Android desactiva su propio HID *host*: un teclado o ratón Bluetooth conectado al teléfono deja de funcionar.
- El dongle lo toma la app: el puntero del propio Android deja de moverse con él.
- Un ratón cuyas interfaces sean todas HID *boot* no es accesible para las apps.
- La tasa de informes la limita Bluetooth clásico (unos 100–130/s).
