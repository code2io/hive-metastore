# Builds the S3A client factory that gives each bucket its own endpoint, region and key
# (peaka-s3/README.md). Runs its unit tests on the way.
FROM maven:3.9-eclipse-temurin-17 AS peaka-s3
WORKDIR /build
COPY peaka-s3/pom.xml .
RUN mvn -q -B dependency:go-offline
COPY peaka-s3/src src
RUN mvn -q -B package

FROM apache/hive:standalone-metastore-4.1.0

ENV JAVA_HOME=/opt/java/openjdk

USER root

RUN microdnf install -y nc && microdnf upgrade -y && microdnf clean all

RUN curl -L https://dev.mysql.com/get/Downloads/Connector-J/mysql-connector-java-8.0.19.tar.gz | tar zxf - && \
    cp mysql-connector-java-8.0.19/mysql-connector-java-8.0.19.jar /opt/hive/lib/ && \
    rm -rf mysql-connector-java-8.0.19 && \
    curl -L --output /opt/hive/lib/postgresql-42.7.14.jar https://jdbc.postgresql.org/download/postgresql-42.7.14.jar && \
    curl -L --output /opt/hive/lib/hadoop-aws-3.4.1.jar https://repo1.maven.org/maven2/org/apache/hadoop/hadoop-aws/3.4.1/hadoop-aws-3.4.1.jar && \
    curl -L --output /opt/hive/lib/aws-java-sdk-bundle-2.54.20.jar https://repo1.maven.org/maven2/software/amazon/awssdk/bundle/2.54.20/bundle-2.54.20.jar

COPY scripts/fix-jars.sh /tmp/fix-jars.sh
RUN sh /tmp/fix-jars.sh && rm /tmp/fix-jars.sh

COPY --from=peaka-s3 /build/target/hms-peaka-s3-1.0.0.jar /opt/hive/lib/

COPY scripts/entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

USER hive
EXPOSE 9083

ENTRYPOINT ["sh", "-c", "/entrypoint.sh"]
