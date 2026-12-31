#!/bin/sh
# LocalStack's free edition forgets its KMS keys on every restart, while Postgres keeps the signing keys encrypted with
# them. Recreating the same key (fixed id and key material) keeps those readable. Local development only: this key
# material is public.
set -e
export AWS_DEFAULT_REGION=eu-central-1
KEY_ID=00000000-0000-0000-0000-00000000c0de
ALIAS=alias/authorization-service-signing-key-encryption-key

awslocal kms describe-key --key-id "$ALIAS" >/dev/null 2>&1 && exit 0

awslocal kms create-key --description "local development only" --tags \
  "TagKey=_custom_id_,TagValue=$KEY_ID" \
  "TagKey=_custom_key_material_,TagValue=bG9jYWwtZGV2ZWxvcG1lbnQta21zLWtleS0wMDAwMDA=" >/dev/null
awslocal kms create-alias --alias-name "$ALIAS" --target-key-id "$KEY_ID"
