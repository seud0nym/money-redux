# Container image for server mode. It wraps the jar that `mvn -B verify` builds (server/target/money-redux.jar),
# so build the jar first; the publish workflow does exactly that and tests it before building the image.
FROM eclipse-temurin:25-jre

# Fixed non-root user. The data folder must not be writable by group or others, so it is owner-only.
RUN groupadd --system --gid 10001 moneyredux \
 && useradd --system --uid 10001 --gid moneyredux --no-create-home --shell /usr/sbin/nologin moneyredux \
 && mkdir /data /data/crash \
 && chown moneyredux:moneyredux /data /data/crash \
 && chmod 700 /data /data/crash

COPY --chown=root:root server/target/money-redux.jar /opt/money-redux/money-redux.jar

ENV MONEYREDUX_MODE=server \
    MONEYREDUX_HOST=0.0.0.0 \
    MONEYREDUX_PORT=8080 \
    MONEYREDUX_DATA_DIR=/data

USER moneyredux:moneyredux
WORKDIR /data
VOLUME /data
EXPOSE 8080

# The port accepting connections is the check; the image has no curl.
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${MONEYREDUX_PORT:-8080}"]

# -Xms128m is a floor, not a cap: unlocking an encrypted book needs a 128 MiB heap (D18.2), which the default heap
# misses on a small memory limit. With more memory the heap still grows to the JVM's default. LaunchHeapTest checks it.
#
# A crash file or a core dump holds the book's data, and a core dump holds its key (D18.7). The crash file goes to the
# owner-only crash/ folder, never to the logs. Core dumps are off twice over: Docker often starts containers with no
# limit on them, so the shell lowers it (it covers native aborts), and the JVM is told not to ask for one when it
# crashes (a host that pipes core dumps to a program ignores the limit). The shell replaces itself with Java, which
# takes the container's signals and any arguments given to `docker run`. CrashFilesTest checks all of this.
ENTRYPOINT ["/bin/sh", "-c", "ulimit -c 0 && exec \"$@\"", "money-redux", \
  "java", "-Xms128m", "-XX:ErrorFile=/data/crash/hs_err_pid%p.log", \
  "-XX:ReplayDataFile=/data/crash/replay_pid%p.log", "-XX:-CreateCoredumpOnCrash", \
  "-jar", "/opt/money-redux/money-redux.jar"]
