# OptimoChat (fase 0)

App Android independiente (`com.optimo.chat`), compañera de Optimo. Esta versión **0.0.1 no es un chat**: es la
pantalla de pruebas de viabilidad de la fase 0 de la especificación técnica. Sin dependencias (solo APIs del
sistema), misma versión de Gradle/AGP/Kotlin que Optimo y misma mecánica de firma con Fusion.

> **Estado:**
> - **Compilado y probado en la JVM** (`pruebas/jvm/probar.sh`): `Bencode`, `Dht` (sin red y contra un nodo DHT falso en loopback), `Puerto`/`Demux` (sockets UDP reales), `GestorConexion`, `QrCodigo`, `AlmacenCifrado`, `Contactos`, `Emparejamiento`,
>   `Informe`, `SondaNat` (identificador de encuentro), `Invitacion`, `UdpFiable`, `Confianza`, `TlsCanal`, `Protocolo`, `AlmacenMensajes` y `Chat`. Incluye vectores del RFC 4648
>   (base32) y del RFC 5869 (HKDF). `UdpFiable` se prueba en una red simulada con pérdida, duplicados y reordenación
>   (hasta 45 % de pérdida): no sustituye a la prueba en red real.
> - **Sin compilar ni probar:** `Identidad`, `EstadoRed`, `TlsFijado`, `FilasSqlite`, `ClaveAlmacen`, las actividades de emparejamiento (`ContactosActivity`, `InvitarActivity`, `AceptarActivity`, `QrVista`, `Ui`, `Servicios`) y `MainActivity`, porque usan APIs de Android
>   y en el entorno de redacción no hay SDK. Hay que compilar en Fusion y corregir lo que salga.
> - **Sin probar en red real:** la parte de red de `Dht` y el punching. Es justo lo que mide la fase 0.

## Pruebas (botones de la pantalla)

| Botón | Prueba | Qué comprueba |
|---|---|---|
| Identidad | P1 | Crea la clave EC P-256 y el certificado en Keystore; muestra la huella |
| Red | P2 | Tipo de red, IPv4, IPv6 global, VPN. Los cambios (Wi-Fi ↔ datos) se anotan solos con su hora |
| NAT | P4 | Pregunta desde un solo socket a varios nodos DHT y compara el puerto externo: estable o simétrico |
| Encuentro + punching | P3 y P5 | Anuncia y busca en la DHT con un secreto de prueba y lanza ráfagas UDP al otro móvil |
| TLS servidor / cliente | P1 | TLS mutuo con huella fijada, por TCP. Debe fallar si la huella no coincide |
| Copiar informe | — | Copia el informe con las IPs enmascaradas (`83.45.*.*:5000`) |

P6 (mantenimiento y batería) y P7 (cambio de red con conexión abierta) se hacen a mano con estas pantallas: ver abajo.

## Cómo probar (sin escribir datos a mano)

1. Emparejar los dos móviles (**Invitar a alguien** en uno, escanear el QR o pegar el enlace en el otro). Eso ya es un primer P1+P5.
2. En cada móvil: tocar el contacto → **Probar conexión** → **Probar ahora**, en los dos con menos de un par de minutos de diferencia.
3. Repetir cambiando de red (Wi-Fi/datos, redes distintas): mínimo 10 intentos por pareja. La pantalla cuenta intentos y aciertos.
4. **Copiar informe** en cada móvil y juntar las líneas. Si la red cambia durante un intento queda anotado y no cuenta para esa pareja.

## Cómo probar a mano (pantalla de pruebas de la fase 0)

1. Instalar en dos móviles. En cada uno: **Identidad** y **Red**.
2. **P1 (TLS), en la misma Wi-Fi:** en el móvil A pulsar *TLS servidor* (sin huella: acepta a cualquiera y anota la del cliente).
   En el móvil B escribir la IP de A y la huella de A, y pulsar *TLS cliente*. Debe salir `OK`.
   Repetir con una huella cambiada en un dígito: debe salir `RECHAZADO`. Probar en Android 8-9 y en 10 o superior si hay móviles de ambas.
3. **P4:** pulsar *NAT* en cada móvil y en cada red (Wi-Fi de casa, datos de cada operador).
4. **P5:** escribir el mismo secreto en los dos móviles y pulsar *Encuentro + punching* en los dos a la vez (en menos de un minuto de diferencia).
   Repetir para cada pareja de redes: misma Wi-Fi, Wi-Fi distinta, Wi-Fi con datos, datos con datos (operadores distintos). Mínimo 10 intentos por pareja.
5. **P7:** con la pantalla de *Red* abierta, activar y desactivar el Wi-Fi. Cada cambio debe aparecer en el registro en menos de 2 s.
6. **P6 (pendiente de herramienta):** el intervalo de latido y la batería con pantalla apagada necesitan una prueba de larga duración
   que se añadirá después de ver los resultados de P4 y P5. Mientras tanto, medir con `adb shell dumpsys batterystats`.
7. **Copiar informe** en cada móvil y juntar los resultados.

## Criterio de continuidad (propuesta)

Continuar con la fase 1 si el punching tiene éxito en más del 50 % de los intentos en la mayoría de las parejas de redes.
Si no, los nodos de ayuda pasan a ser requisito de la versión 1.

## Estructura

`app/src/main/java/com/optimo/chat/`

- `Identidad.kt` — clave y certificado en Keystore, huella.
- `EstadoRed.kt` — tipo de red, IPv6, VPN y cambios.
- `Bencode.kt` — codificación de la DHT (lógica pura, probable en la JVM).
- `Dht.kt` — cliente DHT: consultas, búsqueda iterativa, anuncio. Comparte socket con el transporte.
- `SondaNat.kt` — clasificación de NAT y prueba de encuentro con punching.
- `TlsFijado.kt` — TLS mutuo con confianza fijada por huella.
- `Informe.kt` — enmascarado de IPs.
- `Invitacion.kt` — (fase 1, lógica pura) enlace `optimo://invitar`, prueba de emparejamiento, código de 6 dígitos y HKDF.
  Aún no está conectada a la interfaz.
- `UdpFiable.kt` — (fase 2, lógica pura) flujo fiable y ordenado sobre UDP: ventana deslizante, SACK, RTO, congestión,
  latidos y cierre ordenado. Incluye las interfaces `Canal` y `Datagramas` (`DatagramasUdp` solo vale con socket exclusivo).
- `Puerto.kt` — `Puerto` y `Demux`: UN socket UDP compartido. Un hilo reparte los paquetes del transporte (primer byte 0xA?) a la
  cola de su remoto (`canal(remoto)`) y el resto (DHT, sondas de punching) a `recibir()`. Limita los remotos sin registrar (32).
  Probado en loopback: 500 KB por sentido, tráfico mezclado, paquetes tempranos, spam, nodo DHT falso, encuentro + punching +
  transporte sobre el mismo socket, y clasificación de NAT estable/simétrica.
- `Confianza.kt` — huella y `TrustManager` fijado por huella (lógica pura).
- `TlsCanal.kt` — TLS mutuo con `SSLEngine` sobre cualquier `Canal` (UDP fiable o TCP). Probado en la JVM con TLS 1.3 y 1.2
  sobre una red con pérdidas: huella fijada, rechazo de intrusos, cliente sin certificado, paquetes alterados y
  `close_notify`. Verifica además que el contenido no aparece en claro en los paquetes.
- `Protocolo.kt` — tramas y mensajes (HELLO, MSG, ACK, READ, PING, BYE) con validación estricta de longitudes y UTF-8.
- `AlmacenMensajes.kt` — interfaz de persistencia de una conversación, estados (pendiente, enviado, entregado, leído) y una
  implementación en memoria para pruebas. La de SQLite cifrado llegará con la interfaz.
- `Chat.kt` — conversación con un contacto: cola de salida, un único hilo de envío con ritmo controlado, duplicados,
  confirmaciones de lectura, límites de tasa (60 mensajes y 200 tramas por segundo) y política de reintentos (5 s a 15 min).
  Probado con 11 escenarios: pérdidas, caída y reanudación, inyección de duplicados, entradas inválidas, envíos
  concurrentes, cola acumulada de 200 mensajes y conversación completa sobre TLS y UDP.
- `GestorConexion.kt` — mantiene la conexión con un contacto: encuentro por DHT, punching, `UdpFiable`, TLS con huella fijada
  (servidor = huella menor) y `Chat.atender`; al caer espera con `Reintentos` y repite; `cortar()` para cambios de red y `parar()`.
  Probado en loopback con un nodo DHT falso: entrega de mensajes en cola, reconexión tras un corte sin duplicados, parada rápida
  y rechazo de una clave distinta de la fijada (nunca llega al chat).
- `QrCodigo.kt` — generador de QR (modo byte UTF-8, corrección M, versiones 1–20, hasta 666 bytes), solo para mostrar la
  invitación; la lectura la hace la cámara del sistema. Verificado decodificando 27 imágenes (de 1 a 666 bytes, UTF-8 y una
  invitación real) con OpenCV mediante `pruebas/jvm/qr_verificar.py` (necesita `python3` con `cv2`; si no está, la prueba avisa y se salta).
- `AlmacenCifrado.kt` — almacén de mensajes persistente: `AlmacenCifrado` (lógica de estados y secuencias) sobre un `AlmacenFilas`
  y un `Sellador` (AES-256-GCM, IV aleatorio, el contexto `id|dirección|seq` va como dato autenticado: un bloque movido a otra fila
  o alterado se rechaza). En claro solo quedan id aleatorio, dirección, seq y estado; hora, cuerpo y respuesta van cifrados.
  Probado en la JVM con filas en memoria: mismo contrato que `AlmacenMemoria`, alteración, cambio de bloques, otra clave,
  persistencia al reabrir, concurrencia y un chat completo (40 mensajes por lado) sobre él.
- `FilasSqlite.kt` y `ClaveAlmacen.kt` — (Android, sin compilar) SQLite por contacto y clave AES en Keystore. Las sentencias SQL se
  comprobaron con el SQLite de Python, pero la clase hay que compilarla y probarla en Fusion.
- `Contactos.kt` — `Contacto` (nombre, huella, secreto de 32 bytes), `ContactosMemoria` y `ContactosArchivo` (un archivo cifrado con
  AES-256-GCM, escritura atómica y sin sobrescribir si no se puede leer). Lógica pura, probada en la JVM.
- `Emparejamiento.kt` — emparejar con una invitación: el anfitrión espera y el invitado busca por la DHT (identificador derivado del
  secreto del enlace), TLS con la huella del enlace fijada por el invitado, prueba HMAC con las huellas reales, **código de 6 dígitos que
  las dos personas comparan**, y solo entonces se crea el contacto con un secreto nuevo (HKDF). Plazos para que un par callado no cuelgue,
  3 intentos fallidos máximo en el anfitrión. Probado en la JVM: camino feliz, secreto distinto, intermediario, rechazo, entradas
  malformadas, plazos, y de extremo a extremo sobre DHT falsa + UDP fiable + TLS reales.
- Interfaz de emparejamiento (Android, **sin compilar**): `ContactosActivity` (pantalla principal), `InvitarActivity` (QR + enlace +
  cuenta atrás), `AceptarActivity` (abre `optimo://invitar` desde la cámara del sistema o pegado), `QrVista`, `Ui`, `Servicios`.
- `PruebaContacto.kt` — prueba de conexión con un contacto ya emparejado, sin escribir nada: encuentro con su secreto, punching, UDP
  fiable, TLS con su huella fijada y un eco que mide la latencia. Produce una línea de informe con IP enmascarada, tipo de red e id
  corto (sin nombre). Probada en la JVM con DHT falsa; `ProbarContactoActivity` (Android, sin compilar) la lanza desde el contacto.
- `DescubrimientoLocal.kt` — encuentro en la misma red local por balizas UDP (puerto 47475): dos móviles tras el mismo router ven en
  la DHT la misma IP pública y casi ningún router devuelve esos paquetes hacia dentro (sin «hairpin»), así que sin esto el punching falla
  justo cuando están juntos. La baliza lleva solo un identificador derivado del secreto (cambia cada 2 h) y el puerto del socket
  principal; la IP del otro se toma del origen del paquete. `SondaNat.encuentro` lo usa siempre y funciona incluso sin DHT.
- `Puerto.recibirSonda` / `transporteEntrante` — las sondas de punching (primer byte 'O') van a su propia cola, y se detecta si el
  transporte del otro ya nos alcanza. `SondaNat.encuentro` las atiende en un hilo aparte durante TODO el encuentro: antes la búsqueda
  en la DHT se comía las sondas y respuestas del otro móvil, que daba el encuentro por hecho y se quedaba sin contestación
  («El transporte UDP no conectó»). La búsqueda en la DHT es interrumpible y el plazo máximo se respeta.
- `MainActivity.kt` — pantalla de pruebas (ahora se abre desde «Pruebas de red»).

`pruebas/jvm/` — pruebas de la lógica pura; se ejecutan con `pruebas/jvm/probar.sh` (usa el compilador de Kotlin de Gradle, sin Android ni red).

## Limitaciones conocidas de esta versión

- El identificador de encuentro cambia cada 2 h y el encuentro usa solo la ventana actual: dos móviles que busquen justo a ambos lados
  del cambio no se verán hasta el siguiente intento (pendiente de resolver probando también la ventana adyacente).
- Un fallo al enviar un datagrama UDP ya no aborta el encuentro (`Demux` lo cuenta); los mensajes de fallo incluyen un diagnóstico
  («UDP: N envíos correctos, M fallidos (último fallo: …); red local: X balizas recibidas…») para saber qué parte de la red falla.
- Solo IPv4 en la DHT (los candidatos IPv6 llegan en la fase 2).
- Las consultas a la DHT son secuenciales y con espera de 1,2 s: la búsqueda puede tardar decenas de segundos.
- La prueba TLS usa `SSLSocket` sobre TCP; el paso a `SSLEngine` sobre UDP fiable es de la fase 2.
- Los nodos de arranque están fijos en `Dht.ARRANQUE`.


## Chat sin red (Wi-Fi Direct y Bluetooth LE)

Para hablar sin Internet ni router con un contacto cercano: contactos > tocar contacto > **Chat sin red**. Los dos
moviles pulsan el mismo boton a la vez.

- **Wi-Fi Direct (rapido):** cada movil registra un servicio DNS-SD con nombre derivado del secreto del contacto
  (`Etiquetas.instanciaWifi`), busca el del otro y forma un grupo; entre ambos se abre un socket TCP. Android puede
  pedir aceptar una invitacion en uno de los moviles, y el Wi-Fi normal puede cortarse mientras dura el grupo.
- **Bluetooth LE (lento, mas compatible):** el de huella menor anuncia un servicio GATT con UUID derivado del secreto
  (`Etiquetas.uuidBle`); el otro escanea solo ese UUID, negocia MTU y activa notificaciones. Unos pocos KB/s: texto.
- Encima de ambos va el mismo TLS con huellas fijadas (`SesionOffline`), asi que la privacidad no depende del medio.
  Los anuncios no llevan nombre ni huella, y solo el contacto reconoce la etiqueta.
- Permisos en el momento de uso: Android 12+ BLUETOOTH_SCAN/ADVERTISE/CONNECT (Bluetooth) o NEARBY_WIFI_DEVICES (Wi-Fi
  Direct, Android 13+); antes, «ubicacion» (la app no la lee). En Android 11 o anterior la ubicacion del sistema debe
  estar activada para escanear.
- Mensajes guardados cifrados (`AlmacenCifrado`); los no entregados se reenvian en la siguiente sesion.
- Pruebas JVM (`PruebaOffline.kt`): flujo de bytes en paquetes de 20 B (200 KB), MTU variable, cierre y desbordamiento,
  sesion TLS+chat sobre ese enlace, impostor, plazos y cancelacion. El hardware (`BleEnlace`, `WifiDirectEnlace`,
  `OfflineActivity`) solo se compila en Fusion.

### Envio de archivos (por la misma sesion, tambien sin red)

En «Chat sin red»: **Enviar un archivo** (selector del sistema, sin permisos de almacenamiento). El otro movil ve
«X quiere enviarte "nombre" (tamano)» y decide; nada se guarda sin aceptar. Lo recibido va a un temporal privado de la
app y solo se da por bueno si coinciden tamano y SHA-256; despues **Guardar archivos recibidos** abre «Guardar como»
del sistema (el archivo no se abre ni se ejecuta). Protocolo en `Archivos.kt` (tramas 0x10..0x16, ver su cabecera).

- Un archivo entrante y uno saliente a la vez; nombre limpiado (sin rutas ni caracteres prohibidos).
- **Limite editable** (boton «Limite de archivos», 200 MB por defecto, hasta 1 000 000 MB): vale para lo que envias y lo que aceptas; cada movil usa el suyo. Tambien se rechaza lo que no cabe en el disco libre.
- Trozos de 32 KB a unos 65 por segundo (~2 MB/s como maximo): por debajo del limite de tramas de `Chat`.
  Wi-Fi Direct llega a ese ritmo; por Bluetooth LE sera de unos pocos KB/s (usalo solo para archivos pequenos).
- **Reanudacion:** si la sesion se corta, el receptor conserva lo recibido (una semana). Al volver a ofrecer el mismo archivo (boton «Reanudar el envio» o elegirlo otra vez) el receptor indica cuanto tiene y la huella SHA-256 de ese trozo; el emisor la comprueba contra su archivo y sigue desde ahi, o reinicia de cero si no coincide. Cancelar o rechazar a proposito borra el parcial.
- Pruebas JVM (`PruebaArchivos.kt`): dos sentidos a la vez, rechazo, tramas hostiles (fuera de orden, hash falso,
  ofertas absurdas, ocupado), corte a mitad, cancelacion, 4 MB sin tumbar la sesion.

## Diagnostico Wi-Fi <-> datos (5/12): rafagas desfasadas y anuncio obsoleto

Informe real: Huawei en Wi-Fi (NAT estable) y Xiaomi en datos; 120 s sin exito, 1723 y 627 paquetes enviados, 0 recibidos.
Dos fallos propios, ya corregidos en `SondaNat.encuentro`:

1. **Rafagas sin coincidir.** Cada movil hacia ciclos identicos (~22 s buscando + 15 s de rafaga + pausa) y, al pulsar con
   ~20 s de diferencia, uno rafagueaba mientras el otro buscaba, en todas las rondas. Ahora las rafagas empiezan en
   multiplos de 2 x `rafagaMs` del reloj (30 s en produccion) y duran `rafagaMs`: coinciden aunque se pulse con desfase.
   `sincronizar = false` lo desactiva.
2. **Anuncio obsoleto.** Solo se anunciaba en las rondas 1, 4, 7... En datos moviles el NAT cambio el puerto externo entre
   rondas (27874 -> 41375): el otro movil seguia sondeando el puerto viejo. Ahora se vuelve a anunciar en cuanto cambia
   la direccion externa vista (`Dht.localizar(anunciarSi = ...)`).

Pendiente de confirmar: si el NAT de datos del Xiaomi es simetrico (el puerto externo cambia segun el destino). Para
saberlo: P4 (NAT) en el Xiaomi CON DATOS. Si es simetrico, hara falta un nodo auxiliar o prediccion de puertos.

## Diagnostico de conexion (pantalla «Diagnostico de conexion»)

Un boton, **Comprobar todo**, mide desde la app (todo con IPs enmascaradas, copiable):
- tipo de red, IP local y puerta de enlace, NAT visto desde la DHT (estable o simetrico) e IP externa;
- **UPnP** (SSDP + SOAP al router; `Upnp`/`Igd`) y, si no hay, **NAT-PMP** (`NatPmp`): la IP externa que dice el router y
  si deja abrir el puerto UDP 47477 (10 min). Si esa IP es privada o 100.64/10 => **CGNAT**: no se pueden abrir puertos;
- un **veredicto** en lenguaje llano (`Veredicto`): CGNAT, doble NAT, puerto abierto (puede hacer de rele), router que
  rechaza, sin UPnP/NAT-PMP, o datos moviles con NAT simetrico.
- **Escuchar sondas** / **Enviar sonda**: prueba definitiva entre dos moviles (uno escucha en el puerto, el otro envia a
  IP:puerto y espera el eco). Confirma que el puerto es alcanzable DESDE FUERA.
- El HTTP con el router va por un socket propio (`HttpLocal`) solo a IPs de la red local, para no relajar
  `usesCleartextTraffic=false` en toda la app. Se ignoran respuestas SSDP que apunten fuera de la red local.
