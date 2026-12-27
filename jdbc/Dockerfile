ARG HOME_DIR=/home/grok
ARG GROK_CONNECT_DIR=${HOME_DIR}/grok_connect

FROM maven:3.9-eclipse-temurin-25 as grok_connect_builder

ARG HOME_DIR

ENV GROK_SRC /tmp

ARG GROK_CONNECT_SOURCE_DIR=.

COPY $GROK_CONNECT_SOURCE_DIR/pom.xml /tmp/connectors/pom.xml
COPY $GROK_CONNECT_SOURCE_DIR/server/pom.xml /tmp/connectors/server/pom.xml
COPY $GROK_CONNECT_SOURCE_DIR/serialization/pom.xml /tmp/connectors/serialization/pom.xml
COPY $GROK_CONNECT_SOURCE_DIR/neptune/pom.xml /tmp/connectors/neptune/pom.xml

WORKDIR /tmp/connectors
RUN mvn dependency:go-offline --fail-never

COPY $GROK_CONNECT_SOURCE_DIR /tmp/connectors
ARG GROK_CONNECT_DIR
RUN set -ex ; \
    mvn --batch-mode -Dmaven.test.skip=true package ; \
    mkdir -p ${GROK_CONNECT_DIR} ; \
    mv /tmp/connectors/server/lib ${GROK_CONNECT_DIR}/lib ; \
    mv /tmp/connectors/server/target/grok_connect-*.jar ${GROK_CONNECT_DIR}/grok_connect.jar ; \
    cp /tmp/connectors/jvm.options ${GROK_CONNECT_DIR}/jvm.options ; \
    rm -rf /tmp/*

# main: every driver except the CVE-quarantined ones; extended: only those.
# A separate layer so the expensive maven layer above is FLAVOR-independent.
# providers.conf bakes the /conn allowlist into the image (empty = all with a present
# driver) — ProviderManager reads the file, not an env var, so the partition is
# fixed at build time.
ARG FLAVOR=main
ARG GROK_CONNECT_PROVIDERS=""
RUN set -ex ; \
    EXTENDED_JARS="amazon-neptune-jdbc-driver-3.0.3-grok.jar ImpalaJDBC42.jar" ; \
    printf '%s\n' "${GROK_CONNECT_PROVIDERS}" > ${GROK_CONNECT_DIR}/providers.conf ; \
    cd ${GROK_CONNECT_DIR}/lib ; \
    if [ "$FLAVOR" = "extended" ] ; then \
      for f in * ; do case " $EXTENDED_JARS " in *" $f "*) ;; *) rm -f "$f" ;; esac ; done ; \
    else \
      rm -f $EXTENDED_JARS ; \
    fi

# Runtime rootfs: the Alpine packages the JRE needs (musl) plus busybox for a shell,
# installed into an empty root so apk-tools and OpenSSL stay out of the shipped image.
# APK_REFRESH changes per CI run so a registry layer cache never pins stale packages.
FROM alpine:3.24 as runtime_rootfs
ARG APK_REFRESH=""
RUN set -ex ; \
    echo "apk refresh: ${APK_REFRESH}" ; \
    apk add --no-cache --root /rootfs --initdb \
      --keys-dir /etc/apk/keys --repositories-file /etc/apk/repositories \
      alpine-baselayout alpine-baselayout-data alpine-release \
      busybox busybox-binsh musl zlib libgcc

FROM eclipse-temurin:25.0.5.1_2-jre-alpine-3.24 as jre

FROM scratch as main

COPY --from=runtime_rootfs /rootfs /

ENV JAVA_HOME=/opt/java/openjdk
ENV PATH=${JAVA_HOME}/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
COPY --from=jre ${JAVA_HOME} ${JAVA_HOME}

# The JVM's default charset is UTF-8 since Java 18, but the locale still sets the encoding
# of file names and the console (sun.jnu.encoding): in a minimal image that is
# ANSI_X3.4-1968 (US-ASCII). Force UTF-8.
ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

# Grok user
ARG HOME_DIR
ARG GROK_CONNECT_DIR
ENV GROK_CONNECT_DIR=${GROK_CONNECT_DIR}

RUN addgroup -S -g 2001 grok ; \
    adduser -S -D -u 1001 -G grok -h ${HOME_DIR} -s /bin/sh grok

COPY --chown=grok:grok --from=grok_connect_builder ${GROK_CONNECT_DIR} ${GROK_CONNECT_DIR}
COPY $GROK_CONNECT_SOURCE_DIR/server/northwind ${HOME_DIR}/northwind
# The Crux ddt library when it was fetched (../native/README.md); without it the Java encoders write the results.
COPY $GROK_CONNECT_SOURCE_DIR/native/ /usr/lib/crux_ddt/
ENV GROK_CRUX_DDT_LIB=/usr/lib/crux_ddt/libcrux_ddt.so
# https://docs.aws.amazon.com/sdk-for-java/v1/developer-guide/jvm-ttl-dns.html
RUN echo "networkaddress.cache.ttl=5" >> ${JAVA_HOME}/lib/security/java.security ; \
    java -version

USER grok:grok
WORKDIR ${GROK_CONNECT_DIR}

# GrokConnect
EXPOSE 1234

# Heap from the container's memory limit: a fixed -Xmx4g above a 2Gi limit got the pod OOM-killed before the JVM collected.
# jvm.options: the module and native-access switches the JDBC drivers need on Java 25.
ENTRYPOINT ["java", "@jvm.options", "-Dfile.encoding=UTF-8","-XX:MaxRAMPercentage=75.0", "-classpath", "grok_connect.jar:lib/*", "grok_connect.GrokConnect"]

ARG BRANCH
ARG COMMIT_PUBLIC
LABEL branch=$BRANCH
LABEL commit-public=$COMMIT_PUBLIC

RUN echo "Branch main: $BRANCH" > ${HOME_DIR}/git-info.txt ; \
echo "Commit public: $COMMIT_PUBLIC" >> ${HOME_DIR}/git-info.txt
