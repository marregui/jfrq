# jfrq needs Java 25 or later. JFRQ_JAVA_HOME, when set, names the JDK to use. Otherwise a
# JAVA_HOME whose release file says an older Java is passed over for the JDK macOS's
# 'java_home -v 25+' names, when that is 25 or later (with none, it names the newest it has),
# or else for the java on PATH; the JVM's own error for an older JDK (class file version
# 69.0) names neither tool nor fix.
jfrq_java_major() {
    sed -n -e 's/^JAVA_VERSION="1\.\([0-9]*\).*/\1/p' -e 't' -e 's/^JAVA_VERSION="\([0-9]*\).*/\1/p' \
        "$1/release" 2>/dev/null
}
if [ -n "$JFRQ_JAVA_HOME" ] ; then
    if [ ! -x "$JFRQ_JAVA_HOME/bin/java" ] ; then
        echo "$APP_BASE_NAME: JFRQ_JAVA_HOME=$JFRQ_JAVA_HOME has no bin/java" >&2
        exit 1
    fi
    JAVA_HOME=$JFRQ_JAVA_HOME
elif [ -n "$JAVA_HOME" ] && [ "$(jfrq_java_major "$JAVA_HOME")" -lt 25 ] 2>/dev/null ; then
    jfrq_java_old=$(jfrq_java_major "$JAVA_HOME")
    jfrq_java_found=$( [ -x /usr/libexec/java_home ] && /usr/libexec/java_home -v 25+ 2>/dev/null )
    if [ -n "$jfrq_java_found" ] && [ "$(jfrq_java_major "$jfrq_java_found")" -ge 25 ] 2>/dev/null ; then
        JAVA_HOME=$jfrq_java_found
    else
        echo "$APP_BASE_NAME: JAVA_HOME=$JAVA_HOME is Java $jfrq_java_old, and $APP_BASE_NAME needs 25 or later; trying the java on PATH (set JFRQ_JAVA_HOME to choose one)" >&2
        unset JAVA_HOME
    fi
fi

