# ChronoVault server image: native kernels + shaded engine jar on a JRE 21 base.
FROM eclipse-temurin:21-jdk AS build
RUN apt-get update && apt-get install -y --no-install-recommends cmake g++ make maven && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY pom.xml ./
COPY engine/pom.xml engine/pom.xml
COPY benchmarks/jmh/pom.xml benchmarks/jmh/pom.xml
RUN mvn -q -pl engine -am dependency:go-offline -DskipTests || true
COPY native native
RUN cmake -S native -B native/build -DCMAKE_BUILD_TYPE=Release && cmake --build native/build -j"$(nproc)" && native/build/native_selftest
COPY engine engine
RUN mvn -q -pl engine -am package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /opt/chronovault
COPY --from=build /src/engine/target/chronovault.jar engine/target/chronovault.jar
COPY --from=build /src/native/build/libchronovault.so native/build/libchronovault.so
COPY bin bin
ENV CHRONOVAULT_DATA_DIR=/data/db CHRONOVAULT_NATIVE=/opt/chronovault/native/build
EXPOSE 9000 9009
VOLUME /data
ENTRYPOINT ["/opt/chronovault/bin/chronovault"]
CMD ["server", "--http", "9000", "--ilp", "9009"]
