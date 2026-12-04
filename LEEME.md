# Rastreador Trasteo (Android) — versión 2

App que envía la ubicación GPS del celular a Firebase **en segundo plano**:
funciona con la pantalla apagada y la app cerrada.

Novedades de la versión 2:
- Sin señal, las ubicaciones se guardan en un archivo del celular y se envían
  al volver internet, **aunque el celular se apague o se reinicie**.
- Si el celular se reinicia, **el rastreo arranca solo** (requiere el permiso
  de ubicación "Permitir todo el tiempo").
- Cada celular tiene un **nombre**: puedes rastrear varios a la vez
  (ej. "Camión 1" y "Camión 2") con la misma URL y clave.

Usa la misma base de datos y clave que la app web (`index.html`), que sirve como mapa.

## 1. Obtener el APK (sin instalar nada en tu computador)

1. Crea una cuenta en github.com y un repositorio nuevo (puede ser privado).
2. Sube todo el contenido de esta carpeta (incluida la carpeta oculta `.github`).
   En GitHub: *Add file → Upload files* y arrastra los archivos y carpetas.
3. Ve a la pestaña **Actions**. Se ejecuta "Compilar APK" solo (tarda 3-5 min).
4. Cuando tenga ✅, entra a la ejecución y descarga **rastreador-trasteo-apk**
   (es un .zip que contiene `app-debug.apk`).

Alternativa: abrir la carpeta en Android Studio y usar *Build → Build APK(s)*.

## 2. Instalar en el celular

1. Pasa `app-debug.apk` al celular y ábrelo.
2. Permite "instalar apps de origen desconocido" cuando te lo pida.
3. Si Play Protect avisa, elige "Instalar de todas formas" (es tu propia app).

## 3. Usar

1. Escribe la URL de Firebase y la clave secreta (las mismas de la app web).
2. Pulsa **Iniciar rastreo** y acepta: ubicación precisa, notificaciones y
   "no optimizar batería".
3. Aparece una notificación fija "Rastreando trasteo": eso indica que funciona.
4. Mira el recorrido desde otro dispositivo con la app web en modo **Mapa**.

## Consejos para el trasteo

- En Ajustes → Apps → Rastreador Trasteo → Batería, elige **Sin restricciones**.
  En Xiaomi, Huawei, Oppo o Samsung activa también "Inicio automático" o quita la app
  de "apps en suspensión".
- Celular cargado + power bank conectada.
- Ubícalo cerca de la puerta o el techo de la carga; el metal debilita el GPS.
- Prueba 15 minutos antes del viaje con la pantalla apagada.
