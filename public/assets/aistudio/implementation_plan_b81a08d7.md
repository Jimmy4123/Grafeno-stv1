# Optimización de costes y rendimiento para Firestore (Plan gratuito)

Esta iniciativa convierte la sincronización de **KoriAnime** en una arquitectura **local primero y bajo consumo de nube**, reduciendo drásticamente las escrituras y lecturas facturadas en Firestore para aprovechar al máximo la cuota gratuita (20.000 escrituras y 50.000 lecturas diarias). El progreso y los cambios del usuario siguen guardándose al instante en la base de datos local (Room), pero se agrupan y suben a la nube solo cuando hace falta.

### Revisión del usuario y decisiones críticas

> [!IMPORTANT]
> Estas decisiones fueron confirmadas en la fase de aclaración y guían todo el diseño técnico. Si deseas ajustar algún límite de compresión o tamaño de página, indícalo antes de aprobar.

- **Frecuencia de sincronización confirmada**: Los cambios se guardan en tiempo real en local (Room, cada 5 segundos durante reproducción) y se suben a Firestore únicamente **al pausar, al salir del reproductor, al enviar la app a segundo plano, al cerrar sesión, al pulsar sincronización manual o cada 30 minutos**.
- **Imágenes de perfil confirmadas**: **Sin Firebase Storage** (no requiere activar plan Blaze ni bucket adicional). Se aplicará **compresión fuerte y límites de peso estrictos** en el cliente antes de guardar, manteniendo lectura compatible con perfiles antiguos que ya existan.
- **Listado de perfiles confirmado**: **Carga paginada puntual (25 perfiles por página, rango 20–30)** con cursor y caché en memoria temporal, **sin escuchas continuas en tiempo real** en Comunidad, Administración y Economía.
- **Alcance confirmado**: Optimización integral de **progreso de reproducción, actualizaciones del perfil público, borrados con tombstones y escritura en lotes (`WriteBatch`)**.

---

### 1. Resumen y concepto central

- **Qué hace**: Separa la experiencia instantánea en el dispositivo (Room + DataStore) del tráfico hacia Firestore. Cada episodio de 24 minutos pasa de consumir entre **576 y 1.440 escrituras** en la nube a **entre 1 y 4 escrituras** en el caso típico (ahorro superior al 99 %), y cada pantalla de directorio descarga solo una página pequeña de perfiles en lugar de mantener streams abiertos con documentos de casi 1 MB.
- **Para quién**: Usuarios activos del plan gratuito de Firebase Spark que reproducen varios episodios al día y administran o consultan perfiles de la comunidad.
- **Valor principal**: Permite multiplicar por cientos la capacidad diaria de usuarios simultáneos dentro del plan gratuito sin sacrificar ni la persistencia local ni la integridad entre dispositivos.

---

### 2. Experiencia de usuario y feedback visual

- **Flujos clave**:
  1. *Reproducción continua*: Mientras el usuario ve un episodio, el progreso se guarda cada 5 segundos exclusivamente en Room. No se dispara tráfico a Firestore durante la reproducción normal. Al pausar, cambiar de episodio, salir del reproductor o pasar la app a segundo plano, el progreso pendiente se agrupa en un único envío por episodio. Si el usuario ve de corrido más de 30 minutos sin pausar, un temporizador automático sincroniza los cambios acumulados.
  2. *Biblioteca y perfil público*: Guardar o borrar un anime actualiza Room al instante y marca el elemento en una cola de sincronización pendiente. Los contadores y la actividad reciente del perfil público no se escriben en cada tick ni en cada acción repetida: se consolidan y solo se actualizan si hubo cambios reales respecto al último estado enviado.
  3. *Comunidad, Administración y Economía*: Las listas de usuarios muestran la primera página (25 perfiles) mediante una lectura puntual, con botón **"Cargar más"** para avanzar de página, recarga manual y búsqueda remota puntual. Al cambiar de pestaña dentro del periodo de caché no se vuelve a consultar Firestore.
  4. *Edición de avatar, banner y marco*: Al elegir una imagen o animación, el procesador la redimensiona y comprime de forma más agresiva en WebP/JPEG para reducir el peso del documento en un ~75–85 %, informando con claridad si un archivo animado supera el nuevo tope.
- **Estética y consistencia visual**: Se respeta íntegramente el sistema visual oscuro actual de KoriAnime (Material 3, sin rediseños no solicitados). Solo se añaden controles funcionales discretos de **Cargar más** / **Actualizar** en los listados paginados y el indicador del estado de sincronización pendiente cuando haya cambios sin subir.
- **Estados interactivos y recuperación**:
  - *Cargando*: indicador ligero al pedir la primera página o la siguiente página del directorio.
  - *Sin conexión / error*: los cambios permanecen en la cola persistente local y se reintentan automáticamente al recuperar red o en el siguiente flush, sin perder progreso.
  - *Datos pendientes*: si la app se cierra inesperadamente, la cola persistida en local garantiza que el siguiente inicio de sesión o reconexión envíe el último estado acumulado (sin duplicar escrituras intermedias).

---

### 3. Decisiones clave de producto y compensaciones

- **Cola coalescida con flush cada 30 min / pausa / salida**
  - *Enfoque elegido*: Registrar claves "sucias" (historial, anime guardado, tombstones, actualización de perfil público) de forma persistente y agruparlas por clave única antes de enviarlas a Firestore en los eventos de flush (`ON_STOP`, pausa, cierre del reproductor, cierre de sesión, acción manual o temporizador de 30 minutos).
  - *Por qué*: Si un episodio genera 288 ticks locales de progreso, la cola conserva **solo el último estado** del episodio y realiza **1 sola escritura** al pausar o salir. Además evita multiplicar lecturas y escrituras al actualizar contadores del perfil público.
  - *Alternativas descartadas*: Mantener subidas cada 5 s (agota la cuota con ~15 episodios/día) o escribir cada 2 minutos (12x más escrituras que al pausar/salir/30 min en sesiones largas).
- **Eliminación condicional de tombstones**
  - *Enfoque elegido*: Consultar primero localmente si existe un tombstone para la clave que se acaba de guardar o reproducir. Solo se solicita `deleteSyncTombstone` en Firestore si realmente existe un tombstone local que limpiar o si estuvo marcado en nube.
  - *Por qué*: Hoy cada progreso de 5 s y cada guardado emite una operación `delete` ciega sobre `sync_tombstones` aunque nunca se haya borrado ese anime o episodio.
- **Compresión fuerte sin Firebase Storage**
  - *Enfoque elegido*: Reducir drásticamente los presupuestos máximos de caracteres Base64 / bytes de avatar, banner, banner de comentarios y marco animado, priorizando WebP/JPEG con escalado más compacto (por ejemplo: avatar ≤ 36 KB, marco ≤ 48 KB, banner estático ≤ 64 KB, banner animado/video corto ≤ 110 KB, reduciendo el techo típico de ~950 KB a ~180–260 KB máximo por perfil). Mantener lectura compatible con documentos antiguos ya guardados.
  - *Por qué*: Reduce drásticamente el ancho de banda, la memoria y la latencia en listas paginadas sin requerir plan Blaze ni cambiar infraestructura.
  - *Alternativas descartadas*: Firebase Storage (descartado por el usuario para mantener 100 % del proyecto en el plan gratuito sin bucket adicional).
- **Lecturas paginadas puntuales (`get` + `limit(25)` + `startAfter`)**
  - *Enfoque elegido*: Reemplazar los listeners en tiempo real ilimitados en Comunidad, Administración y Economía por un controlador de paginación compartido con caché en memoria (TTL de 5 minutos), recarga explícita y búsqueda puntual.
  - *Por qué*: Cada listener abierto vuelve a facturar lecturas cada vez que cualquier usuario actualiza su actividad o contadores. Con 100 usuarios, un cambio provocaba hasta 100 lecturas de ~950 KB cada una.
- **Escrituras en lotes (`WriteBatch`) y supresión de no-ops**
  - *Enfoque elegido*: Agrupar múltiples borrados, tombstones y actualizaciones en el flush mediante `WriteBatch` (en bloques de hasta 400–450 operaciones, por debajo del límite de 500 de Firestore) y omitir escrituras cuando los datos calculados coincidan con el último snapshot subido.
  - *Por qué*: Nota transparente de facturación: Firestore cobra por documento dentro de un batch, no por batch; el ahorro real proviene de **deduplicar/coalescer** y **omitir escrituras innecesarias**, mientras que los lotes aseguran atomicidad, menos roundtrips y cero reintentos parciales.

> [!NOTE]
> Las reglas de Firestore actuales permiten campos multimedia grandes para perfiles ya creados. Se mantendrá una política compatible para no bloquear perfiles existentes en lecturas/actualizaciones de contadores, pero el cliente aplicará siempre los nuevos límites comprimidos al subir medios nuevos y validará el tope en el modelo/procesador antes de escribir.

---

### 4. Arquitectura técnica y estrategia de datos *(Referencia técnica)*

```text
┌─────────────────────────────────────────────────────────────────────────┐
│                    CAPA DE UI (Tiempo real vía Room)                    │
│  Reproductor        Biblioteca/Detalle      Comunidad / Admin / Economía│
│  (tick 5s local,    (upsert/delete local    (página 25, Cargar más,     │
│   flush pausa/salir) instantáneo)            recarga manual, búsqueda)  │
└───────────┬──────────────────┬──────────────────────────┬───────────────┘
            │                  │                          │
            ▼                  ▼                          ▼
┌───────────────────┐  ┌──────────────────────┐  ┌────────────────────────┐
│   Room / DataStore│  │  Cola de Sync Diferida│  │ Paginador de Perfiles  │
│  - watch_history  │  │  (dirty keys persist. │  │ - limit(25)+startAfter │
│  - saved_anime    │─▶│   + deduplicación)    │  │ - caché RAM TTL 5 min  │
│  - sync_tombstones│  │  Triggers de flush:   │  │ - sin listener continuo│
│  - perfil local   │  │   • Pausa / salida    │  └───────────┬────────────┘
└───────────────────┘  │   • App a 2º plano    │              │
                       │   • Cada 30 minutos   │              │
                       │   • Logout / manual   │              │
                       └───────────┬───────────┘              │
                                   │                          │
                    ┌──────────────▼──────────────┐           │
                    │  Coalescer + WriteBatch     │           │
                    │  • 1 escritura / episodio   │           │
                    │  • Delete tombstone solo si │           │
                    │    realmente existe         │           │
                    │  • Diff de perfil público   │           │
                    │    (omite si no cambió)     │           │
                    └──────────────┬──────────────┘           │
                                   ▼                          ▼
                        ┌──────────────────────────────────────────┐
                        │    Firestore (Plan gratuito optimizado)  │
                        │  • users/{uid}/watch_history             │
                        │  • users/{uid}/saved_anime               │
                        │  • users/{uid}/sync_tombstones           │
                        │  • public_profiles (imágenes comprimidas)│
                        └──────────────────────────────────────────┘
```

- **Modelo de datos y estado de la cola**:
  - Una estructura persistente y ligera en preferencias (JSON compacto por UID) guarda únicamente los **identificadores pendientes**: claves de `watch_history` modificadas o borradas, slugs de `saved_anime` modificados o borrados, claves de `sync_tombstones` realmente creados/a eliminar y una bandera booleana `publicProfileDirty`.
  - Un mapa de último snapshot subido (en memoria y hash ligero local) evita reescribir `public_profiles/{uid}` o `watch_history` si no cambió ningún campo relevante (o si el delta de contadores/actividad es nulo).
  - Un estado observable ligero expone si hay cambios locales pendientes y la marca de la última sincronización exitosa.
- **Mapeo de interacciones y flujos**:
  - *Reproducción*: tick cada 5 s → Room local + marca dirty en cola (0 escrituras Firestore). Al pausar, cambiar de capítulo, salir del reproductor o pasar la app a `ON_STOP` → `flushPendingSync(reason)`. Temporizador periódico cada 30 min ejecuta el mismo `flushPendingSync` solo si existen claves dirty y hay sesión activa con red.
  - *Guardado / borrado*: actualiza Room y `sync_tombstones` local, marca dirty en cola y dispara actualización diferida de `public_profiles` (con diff). Al limpiar listas completas, `WriteBatch` agrupa tombstones y borrados en bloques atómicos.
  - *Borrado condicional de tombstones*: `deleteSyncTombstone` solo se añade al batch cuando el registro de tombstone existía localmente antes del guardado/reproducción.
  - *Directorios de perfiles*: Comunidad, Administración y Economía consumen páginas de 25 documentos con `orderBy("updatedAtMs", DESC).limit(25)` y cursor `startAfter(lastDocument)`. La recarga invalida caché y consulta la primera página; el botón **"Cargar más"** agrega la siguiente página sin duplicados.
  - *Compresión multimedia*: Se ajustan los topes en el procesador y constantes de medios (avatar, marco, banner estático y animado) con reescalado progresivo y menor calidad inicial antes de codificar en Base64. Los perfiles antiguos con medios más pesados siguen siendo legibles sin romperse; al editar cualquier medio nuevo se aplica el tope compacto.
- **Pruebas y verificación planificadas**:
  - Pruebas unitarias JVM/Robolectric para: coalescencia de múltiples ticks en 1 sola escritura, flush en pausa/salida/30 min, supresión de `deleteSyncTombstone` cuando no hay tombstone, diff que omite escrituras sin cambios en `public_profiles`, división de batches grandes (< 450 ops), paginación sin duplicados con caché TTL y compresión dentro de los nuevos topes.
  - Compilación completa y validación de reglas si se ajustan límites compatibles con documentos existentes.

---

### Estimación de ahorro esperada

| Escenario | Antes | Después | Reducción |
| --- | --- | --- | --- |
| 1 episodio de 24 min visto de corrido | ~576–1.440 escrituras | ~1–4 escrituras (solo al pausar/salir/30 min) | **> 99 %** |
| Guardar/quitar anime sin tombstone previo | 4–5 operaciones (incluye delete ciego) | 1–2 escrituras agrupadas (sin delete ciego) | **~60–75 %** |
| Abrir Comunidad / Admin / Economía (100 perfiles) | Stream continuo (~95 MB potencial + re-lecturas) | 1 lectura puntual de 25 perfiles comprimidos (~4–6 MB máx, y con caché al volver) | **~85–95 %** |
| Peso máximo estimado por perfil nuevo | Hasta ~950 KB | ~180–260 KB | **~75 %** |
