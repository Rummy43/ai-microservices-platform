FROM confluentinc/cp-schema-registry:7.5.0

# Bake the MSK IAM auth JAR into the schema-registry lib directory.
# Confluent's launch script already loads /usr/share/java/schema-registry/*, so the
# JAR is on the server's classpath without extra config. (The image's preflight,
# `cub kafka-ready`, builds its own classpath from CUB_CLASSPATH and never sees this
# JAR; the prod overlay replaces the ensure script with a no-op — see
# k8s/overlays/prod/schema-registry/ensure-configmap.yaml.)
# Docker ADD saves remote files as mode 600 (root-only) — chmod so appuser can read it.
USER root
ADD https://repo1.maven.org/maven2/software/amazon/msk/aws-msk-iam-auth/2.3.2/aws-msk-iam-auth-2.3.2-all.jar \
    /usr/share/java/schema-registry/aws-msk-iam-auth.jar
RUN chmod 644 /usr/share/java/schema-registry/aws-msk-iam-auth.jar
USER appuser
