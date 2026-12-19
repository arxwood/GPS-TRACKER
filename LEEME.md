# Rastreador GPS

Rastreo personal de dispositivos **Android**. La app envía la ubicación en segundo plano
(pantalla apagada, app cerrada) y la web muestra los dispositivos en un mapa, en tiempo casi real.

## Estructura

| Carpeta / archivo | Qué es |
|---|---|
| `app/`, `build.gradle`, `settings.gradle` | App Android (Java). Se compila con GitHub Actions. |
| `docs/index.html` | Web del mapa. Se publica con GitHub Pages. |
| `.github/workflows/build.yml` | Compila el APK en cada push. |

## 1. Obtener el APK

1. Ve a la pestaña **Actions** del repositorio.
2. Abre la última ejecución de **Compilar APK** (con ✅).
3. Descarga **rastreador-gps-apk** (un .zip con `app-debug.apk`).

## 2. Instalar en el celular

1. Pasa `app-debug.apk` al celular y ábrelo.
2. Permite "instalar apps de origen desconocido" si lo pide.

## 3. Configurar y rastrear

1. Abre la app y escribe la **URL de Firebase** y la **clave secreta**
   (la misma en todos tus dispositivos; pulsa *Generar clave nueva* la primera vez).
2. Escribe un **nombre** para el dispositivo (distinto en cada celular).
3. Pulsa **Iniciar rastreo** y acepta: ubicación precisa, "permitir todo el tiempo",
   notificaciones y "no optimizar batería".
4. Verás una notificación fija "Rastreando": eso indica que funciona.

El intervalo recomendado es de **10 a 15 segundos**.

## 4. Ver el mapa en la web

1. Abre la web publicada (ver abajo).
2. Pestaña **Mapa** → **Configuración**: escribe la misma URL y clave.
3. Cada dispositivo aparece como un marcador de color con su nombre.

### Publicar la web (GitHub Pages)

1. En el repositorio, ve a **Settings → Pages**.
2. En *Source* elige **Deploy from a branch**, rama `main`, carpeta **/docs**.
3. Guarda. La web queda en `https://<tu-usuario>.github.io/<repo>/`.

## Consejos

- En Ajustes → Apps → Rastreador GPS → Batería, elige **Sin restricciones**.
  En Xiaomi, Huawei, Oppo o Samsung activa también "Inicio automático".
- Celular cargado, idealmente con cargador conectado.
- Ponlo donde tenga vista al cielo; el metal debilita el GPS.

## Seguridad

La clave secreta es la única protección: quien la tenga puede ver y borrar los datos.
Las reglas de Firebase deben permitir leer y escribir solo en `track/<clave>`.
No compartas la clave ni la subas al repositorio.
