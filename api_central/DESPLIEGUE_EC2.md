# Desplegar la API central en una EC2

Requisitos: el bucket, la política y el rol de [GUIA_BUCKET.md](../GUIA_BUCKET.md), y una EC2 con Ubuntu (2 GB de RAM,
por ejemplo `t3.small`, y 20 GB de disco) con **Elastic IP** y el rol asignado. En el security group, de entrada solo
SSH desde su IP: la API no se publica.

## 1. Instalar Docker en la EC2

```bash
sudo apt update && sudo apt install -y docker.io docker-compose-v2
sudo usermod -aG docker $USER      # cierre la sesión SSH y vuelva a entrar
```

En una instancia de 2 GB, agregue memoria de intercambio: compilar la API y la web a la vez puede agotarla.

```bash
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

## 2. Bajar el código (en la EC2)

El repositorio es privado: cree una llave de solo lectura para este servidor.

```bash
ssh-keygen -t ed25519 -N '' -f ~/.ssh/id_ed25519
cat ~/.ssh/id_ed25519.pub
```

Agregue esa línea en GitHub, en el repositorio: **Settings > Deploy keys > Add deploy key**, sin permiso de escritura.

```bash
git clone git@github.com:arielmineros/boveda_fiscal.git
```

## 3. Configurar (en la EC2)

```bash
cd ~/boveda_fiscal/api_central
cp .env.prod.ejemplo .env && chmod 600 .env
cp clientes.ejemplo.yml clientes.yml
mkdir -p datos respaldos
nano .env          # claves (incluida BOVEDA_CLAVE_MAESTRA, con openssl rand -hex 24), llaves y región del bucket
nano clientes.yml  # revise URL y códigos
```

## 4. Permitir la EC2 en cada Odoo

En el nginx de cada Odoo, `/boveda/` debe aceptar la **Elastic IP** de la EC2.

## 5. Pasar el índice y los archivos de la PC (recomendado)

Así no se vuelve a descargar lo que ya tiene. En su PC, dentro de `api_central/`:

```bash
docker-compose exec -T db pg_dump -U boveda -Fc boveda > datos/respaldo/indice_para_ec2.dump
rsync -av datos/almacen datos/respaldo/indice_para_ec2.dump ubuntu@IP:~/boveda_fiscal/api_central/datos/
```

En la EC2, **antes** de arrancar la API por primera vez:

```bash
C="docker compose -f docker-compose.prod.yml"
$C up -d db
sleep 15
$C exec -T db pg_restore -U boveda -d boveda --no-owner < datos/indice_para_ec2.dump
```

Los códigos de `clientes.yml` deben ser los mismos que en la PC (`piloto` y `biggest`). Si prefiere empezar de cero,
salte este paso.

## 6. Arrancar

```bash
docker compose -f docker-compose.prod.yml up --build -d
docker compose -f docker-compose.prod.yml logs api | grep -E "Almacén en|registrado|ERROR"
```

Debe decir `Almacén en s3://boveda-fiscal-ipcom-prueba (GOVERNANCE, 1 días)` y los dos clientes. La primera compilación
tarda unos minutos.

## 7. Copiar y verificar

```bash
T="Authorization: Bearer $(grep ^BOVEDA_ADMIN_TOKEN= .env | cut -d= -f2-)"; A=http://127.0.0.1:8080/api/admin
pedir() { curl -sS -H "$T" -X POST -H 'Content-Type: application/json' -d "$2" $A/clientes/$1/sincronizaciones; echo; }

pedir piloto  '{"modo":"copiar","max_archivos":0}'     # solo si hizo el paso 5
pedir biggest '{"modo":"copiar","max_archivos":0}'
curl -sS -H "$T" $A/sincronizaciones/ID                # con el id que devolvió; espere TERMINADA
pedir piloto  '{"modo":"incremental","max_archivos":20}'
pedir piloto  '{"modo":"verificar"}'
```

En `biggest` la carga inicial está a medias: `verificar` reportará como pendiente casi todo, y es lo esperado.

## 8. La web

La web corre en el servidor, en `127.0.0.1:8088`, sin publicarse. Desde su PC abra un túnel y entre a
http://127.0.0.1:8088 con `BOVEDA_ADMIN_USUARIO` y `BOVEDA_ADMIN_CLAVE`:

```bash
ssh -L 8088:127.0.0.1:8088 ubuntu@IP
```

Si la API de su PC sigue encendida, detenga su web o use otro puerto a la izquierda (`-L 9088:127.0.0.1:8088`).
No abra ese puerto en el security group: no tiene HTTPS.

Allí se agregan empresas con su llave y se define el horario de cada una.

### Publicarla en un dominio con nginx-proxy

Si el servidor ya tiene `nginxproxy/nginx-proxy` con `acme-companion`, apunte el dominio a la Elastic IP y vea en qué
red está el proxy:

```bash
docker inspect -f '{{range $red, $v := .NetworkSettings.Networks}}{{$red}} {{end}}' nginx
```

Agregue a `.env` (con la red que salió) y vuelva a levantar:

```
COMPOSE_FILE=docker-compose.prod.yml:docker-compose.nginx-proxy.yml
BOVEDA_DOMINIO=boveda.midominio.com
BOVEDA_PROXY_RED=bridge
BOVEDA_API_IP=172.17.0.1
```

```bash
docker compose up --build -d
```

Con `COMPOSE_FILE` en `.env` ya no hace falta `-f`, y **no lo ponga** en los comandos de los otros pasos. La API deja de
estar en `127.0.0.1`: en el paso 7 use `A=http://172.17.0.1:8080/api/admin`. No abra esos puertos en el security group.
Desde ese momento cualquiera con el token de administración puede entrar desde internet: guárdelo como una contraseña.

## 9. Sincronización automática

Cada empresa tiene su interruptor **Sincronizar automáticamente**, apagado al principio. `BOVEDA_PROGRAMACION_ACTIVA`
en `.env` es el interruptor general (`true` por defecto; con `false` nada corre solo).

**Ojo:** al activarlo en una empresa con la carga inicial pendiente (`biggest`, unos 64 900 archivos), esa noche empieza
a continuarla. `BOVEDA_MAX_ARCHIVOS` limita cada corrida, pero se lanza otra a los 5 minutos hasta terminar.

## 10. Actualizar

```bash
cd ~/boveda_fiscal && git pull
cd api_central && docker compose -f docker-compose.prod.yml up --build -d
docker compose -f docker-compose.prod.yml ps     # api, db y web deben quedar "healthy"
```

`.env`, `clientes.yml`, `datos/` y `respaldos/` no están en git: `git pull` no los toca.

## Límites de esta versión

- Los respaldos del índice quedan en `respaldos/`, **en el mismo servidor**. Cópielos fuera o active snapshots del
  disco (AWS Backup o Data Lifecycle Manager).
- La verificación semanal todavía no es automática.
