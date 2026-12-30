# Guía: bucket de la bóveda fiscal en S3

Todo esto se hace **una sola vez** en la cuenta AWS de la bóveda (la cuenta aparte), excepto el paso 5, que se repite en la cuenta de cada cliente.

Variables usadas abajo:

```bash
export BUCKET=boveda-fiscal-NOMBRE        # nombre único global
export REGION=us-east-1
export CUENTA_BOVEDA=999999999999         # cuenta de la bóveda
```

> **Antes de empezar: GOVERNANCE o COMPLIANCE.**
> - **COMPLIANCE**: nadie puede borrar ni acortar la retención, ni siquiera el usuario root, durante 10 años. Es lo correcto para producción, pero cualquier archivo que se suba por error también se queda 10 años.
> - **GOVERNANCE**: un administrador con el permiso `s3:BypassGovernanceRetention` sí puede borrar.
>
> **Recomendación:** cree primero un bucket de prueba (`boveda-fiscal-NOMBRE-prueba`) en GOVERNANCE con retención de 1 día y haga ahí las pruebas del primer cliente. El bucket real lo crea en COMPLIANCE con 10 años.

## 1. Crear el bucket con Object Lock (activa el versionado automáticamente)

```bash
# En us-east-1 NO se pasa --create-bucket-configuration; en otras regiones sí:
aws s3api create-bucket --bucket $BUCKET --region $REGION \
  --object-lock-enabled-for-bucket
#  (otras regiones: agregar --create-bucket-configuration LocationConstraint=$REGION)

aws s3api get-bucket-versioning --bucket $BUCKET     # debe decir "Enabled"
```

## 2. Retención por defecto de 10 años

```bash
aws s3api put-object-lock-configuration --bucket $BUCKET \
  --object-lock-configuration '{
    "ObjectLockEnabled": "Enabled",
    "Rule": { "DefaultRetention": { "Mode": "COMPLIANCE", "Years": 10 } }
  }'
```

Cada objeto (y cada versión nueva) queda bloqueado 10 años **desde que se sube**. Para los documentos históricos de 2017, por ejemplo, el bloqueo dura hasta 2036, más de lo que exige la ley. Eso es lo seguro y casi no cuesta más.

## 3. Bloqueo de acceso público, dueño del objeto y cifrado

```bash
aws s3api put-public-access-block --bucket $BUCKET \
  --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true

# Los objetos que suben las cuentas de los clientes pasan a ser de la cuenta de la bóveda
aws s3api put-bucket-ownership-controls --bucket $BUCKET \
  --ownership-controls 'Rules=[{ObjectOwnership=BucketOwnerEnforced}]'

# Cifrado SSE-S3 (no requiere permisos KMS entre cuentas)
aws s3api put-bucket-encryption --bucket $BUCKET \
  --server-side-encryption-configuration '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"},"BucketKeyEnabled":true}]}'
```

## 4. Ciclo de vida a clase fría

```bash
aws s3api put-bucket-lifecycle-configuration --bucket $BUCKET \
  --lifecycle-configuration file://politicas/ciclo-de-vida.json
```

La regla mueve a **Glacier Instant Retrieval** a los 90 días y a **Deep Archive** a los 2 años, solo para objetos de más de 128 KB. Los JSON (y PDF) más pequeños se quedan en Standard. Moverlos costaría más que dejarlos, por el cobro mínimo por objeto y por transición de las clases frías. Recuperar algo de Deep Archive tarda hasta 12 horas. Si eso no es aceptable para una auditoría, quite la segunda transición.

## 5. Rol de escritura en la cuenta de CADA cliente

Ejecutar con credenciales de la cuenta del cliente. Reemplace `BUCKET` y `CODIGO_CLIENTE` en `politicas/rol-cliente-permisos.json` (se recomienda una copia por cliente).

```bash
export CODIGO=cliente01
sed "s/BUCKET/$BUCKET/; s/CODIGO_CLIENTE/$CODIGO/" politicas/rol-cliente-permisos.json > /tmp/permisos-$CODIGO.json

aws iam create-role --role-name boveda-fiscal-escritor \
  --assume-role-policy-document file://politicas/rol-cliente-confianza-ec2.json
aws iam put-role-policy --role-name boveda-fiscal-escritor \
  --policy-name boveda-fiscal-s3 --policy-document file:///tmp/permisos-$CODIGO.json

aws iam create-instance-profile --instance-profile-name boveda-fiscal-escritor
aws iam add-role-to-instance-profile --instance-profile-name boveda-fiscal-escritor \
  --role-name boveda-fiscal-escritor

# Asociar a la EC2 de Odoo (si la instancia YA tiene un rol, en vez de esto
# agregue la política "boveda-fiscal-s3" a ese rol existente y use su nombre en clientes.csv)
aws ec2 associate-iam-instance-profile --instance-id i-XXXXXXXX \
  --iam-instance-profile Name=boveda-fiscal-escritor
```

Si quiere el rol **de solo escritura estricto**, borre el bloque `LeerSuPrefijoOpcional` de la política y genere la política del bucket con `--sin-lectura` (paso 6). El script sigue funcionando: la idempotencia se apoya en su estado local y el modo `verificar` se corre con `--sin-s3`. A cambio, si se pierde el estado local de una EC2, la siguiente carga histórica vuelve a subir todo como versiones nuevas. Eso no borra nada, pero duplica espacio.

## 6. Política del bucket entre cuentas (en la cuenta de la bóveda)

Llene `politicas/clientes.csv` (una fila por cliente: código, número de cuenta AWS y nombre del rol) y genere:

```bash
python3 politicas/generar_politica_bucket.py --bucket $BUCKET \
  --cuenta-boveda $CUENTA_BOVEDA --clientes politicas/clientes.csv > /tmp/politica-bucket.json
aws s3api put-bucket-policy --bucket $BUCKET --policy file:///tmp/politica-bucket.json
```

La política hace cuatro cosas:
- Cada rol de cliente solo puede hacer `PutObject` (y `AbortMultipartUpload`, para cancelar una subida por partes) en `s3://BUCKET/<su-codigo>/*`, y opcionalmente leer ese mismo prefijo.
- Nadie fuera de la cuenta de la bóveda puede borrar, cambiar la retención, poner o quitar retenciones legales ni cambiar ACL.
- Se niega todo acceso sin TLS.
- Un cliente no puede ver ni escribir en el prefijo de otro.

**Importante:** el rol tiene que existir antes de aplicar la política (paso 5), o AWS rechaza el ARN.

## 7. Comprobar desde la EC2 del cliente

```bash
aws sts get-caller-identity        # debe mostrar .../boveda-fiscal-escritor/...
echo prueba > /tmp/p.txt
aws s3api put-object --bucket $BUCKET --key cliente01/_prueba/p.txt --body /tmp/p.txt \
  --checksum-algorithm SHA256       # debe funcionar
aws s3api put-object --bucket $BUCKET --key cliente02/_prueba/p.txt --body /tmp/p.txt \
  --checksum-algorithm SHA256       # debe dar AccessDenied
```

(En el bucket COMPLIANCE ese `p.txt` de prueba se quedará 10 años, así que haga esta prueba en el bucket de prueba.)

## Opcional

- **Copia en otra región:** replicación (CRR) a un segundo bucket con Object Lock.
- **Alertas:** notificaciones de eventos o CloudTrail data events sobre el bucket.
- **Inventario:** S3 Inventory diario (CSV con tamaño, clase y estado del bloqueo) para auditorías.

