# Guía: bucket S3 para la API central

Se hace en la cuenta AWS de la bóveda. Las empresas no necesitan cuenta AWS ni permisos en el bucket: solo la API
escribe en él. (La guía del script `boveda_sync.py`, con un rol por cliente, está en
[GUIA_BUCKET_script.md](GUIA_BUCKET_script.md).)

No hace falta instalar nada: abra **CloudShell** en la consola de AWS (icono `>_`), que ya trae `aws`, y suba los dos
archivos de `politicas/` con **Actions > Upload file**.

## Antes de empezar

| Bucket | Retención | Para qué |
|---|---|---|
| `boveda-fiscal-NOMBRE-prueba` | **GOVERNANCE, 1 día** | Fase 3B. Los errores se pueden borrar |
| `boveda-fiscal-NOMBRE` | **COMPLIANCE, 10 años** | Definitivo. **Nada de lo que se suba se puede borrar, ni con la cuenta raíz** |

Cree primero solo el de prueba. En la cuenta: MFA en el usuario raíz y una alerta de facturación (por ejemplo, 10 USD
al mes).

## 1. Crear el bucket de prueba

```bash
export REGION=us-east-1
export BUCKET=boveda-fiscal-NOMBRE-prueba      # cambie NOMBRE; debe ser único en todo AWS

# en otra región, agregue: --create-bucket-configuration LocationConstraint=$REGION
aws s3api create-bucket --bucket $BUCKET --region $REGION --object-lock-enabled-for-bucket

aws s3api put-object-lock-configuration --bucket $BUCKET --object-lock-configuration \
  '{"ObjectLockEnabled":"Enabled","Rule":{"DefaultRetention":{"Mode":"GOVERNANCE","Days":1}}}'

aws s3api put-public-access-block --bucket $BUCKET --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true

aws s3api put-bucket-encryption --bucket $BUCKET --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'

aws s3api put-bucket-lifecycle-configuration --bucket $BUCKET --lifecycle-configuration file://ciclo-de-vida.json
```

El ciclo de vida solo mueve a Glacier Instant Retrieval lo que pasa de 128 KB (casi ningún DTE). No usa Deep Archive,
porque la verificación semanal lee todos los archivos y de ahí no se pueden leer al momento.

## 2. Usuario para la API en la PC (solo pruebas)

```bash
sed "s/BUCKET/$BUCKET/g" api-permisos.json > permisos.json
aws iam create-user --user-name boveda-api-prueba
aws iam put-user-policy --user-name boveda-api-prueba --policy-name boveda-s3 --policy-document file://permisos.json
aws iam create-access-key --user-name boveda-api-prueba
```

El último comando muestra `AccessKeyId` y `SecretAccessKey` una sola vez. Cópielos directo al `.env`; no los pegue en
chats ni correos. El usuario no puede borrar ni cambiar retenciones.

En producción no hay llaves: la misma política va en un **rol** asignado a la EC2 de la API.

## 3. Conectar la API

En `api_central/.env`:

```
BOVEDA_ALMACEN_TIPO=s3
BOVEDA_S3_BUCKET=boveda-fiscal-NOMBRE-prueba
BOVEDA_S3_REGION=us-east-1
BOVEDA_S3_RETENCION=GOVERNANCE
AWS_ACCESS_KEY_ID=...
AWS_SECRET_ACCESS_KEY=...
```

```bash
cd api_central
docker-compose rm -sf api && docker-compose up --build -d
docker-compose logs api | grep "Almacén en"      # Almacén en s3://... (GOVERNANCE, 1 días)
```

Si el bucket no tiene versiones u Object Lock, o su retención no es la de `BOVEDA_S3_RETENCION`, la API no arranca.

## 4. Copiar lo que ya está en disco y verificar

```bash
T="Authorization: Bearer $(grep ^BOVEDA_ADMIN_TOKEN= .env | cut -d= -f2-)"; A=http://127.0.0.1:8080/api/admin
# max_archivos 0 = todos; sin él vale BOVEDA_MAX_ARCHIVOS
curl -H "$T" -X POST -H 'Content-Type: application/json' -d '{"modo":"copiar","max_archivos":0}' $A/clientes/piloto/sincronizaciones
curl -H "$T" $A/sincronizaciones/ID              # con el id que devolvió
curl -H "$T" -X POST -H 'Content-Type: application/json' -d '{"modo":"verificar"}' $A/clientes/piloto/sincronizaciones
```

Repita con `biggest`. Con la API en modo `s3`, lo que se descargue de Odoo va directo al bucket, ya no al disco.

Las pruebas de permisos y de velocidad están en la fase 3B de [Fases.md](Fases.md).

## Bucket definitivo

Solo con la fase 3B aprobada y los códigos de cliente confirmados (son la primera carpeta y se quedan 10 años). Son los
mismos pasos, con otro nombre y en el paso 1:
`"DefaultRetention":{"Mode":"COMPLIANCE","Years":10}`. En `.env`, `BOVEDA_S3_RETENCION=COMPLIANCE`.
