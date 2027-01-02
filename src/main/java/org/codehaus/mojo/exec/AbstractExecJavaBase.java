package org.codehaus.mojo.exec;

import javax.inject.Inject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;
import org.codehaus.plexus.PlexusContainer;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.resolution.VersionRangeRequest;
import org.eclipse.aether.resolution.VersionRangeResolutionException;
import org.eclipse.aether.resolution.VersionRangeResult;

import static java.util.stream.Collectors.toList;

/**
 * Abstract base class for ExecJavaMojo implementations (Java 8 and Java 9+).
 * Contains all common code shared between the Java 8 base and Java 9+ version.
 *
 * @since 3.6.2
 */
public abstract class AbstractExecJavaBase extends AbstractExecMojo {
    /**
     * @deprecated no longer used: the plugin never stops a thread
     */
    @Deprecated
    protected static final String THREAD_STOP_UNAVAILABLE =
            "Thread.stop() is unavailable in this JRE version, cannot force-stop any threads";

    /**
     * The main class to execute.<br>
     * With Java 9 and above you can prefix it with the modulename, e.g. <code>com.greetings/com.greetings.Main</code>
     * Without modulename the classpath will be used, with modulename a new modulelayer will be created.
     * <p>
     * Note that you can also provide a {@link Runnable} fully qualified name.
     * The runnable can get constructor injections either by type if you have maven in your classpath (can be provided)
     * or by name (ensure to enable {@code -parameters} Java compiler option) for loose coupling.
     * Current support loose injections are:
     * <ul>
     *     <li><code>systemProperties</code>: <code>Properties</code>, session system properties</li>
     *     <li><code>systemPropertiesUpdater</code>: <code>BiConsumer&lt;String, String&gt;</code>, session system properties update callback (pass the key/value to update, null value means removal of the key)</li>
     *     <li><code>userProperties</code>: <code>Properties</code>, session user properties</li>
     *     <li><code>userPropertiesUpdater</code>: <code>BiConsumer&lt;String, String&gt;</code>, session user properties update callback (pass the key/value to update, null value means removal of the key)</li>
     *     <li><code>projectProperties</code>: <code>Properties</code>, project properties</li>
     *     <li><code>projectPropertiesUpdater</code>: <code>BiConsumer&lt;String, String&gt;</code>, project properties update callback (pass the key/value to update, null value means removal of the key)</li>
     *     <li><code>highestVersionResolver</code>: <code>Function&lt;String, String&gt;</code>, passing a <code>groupId:artifactId</code> you get the latest resolved version from the project repositories</li>
     * </ul>
     * <p>
     * Required, unless {@link #executableDependency} is set: the plugin then runs the <code>Main-Class</code> entry
     * of that dependency's manifest, and fails if the manifest has none.
     * </p>
     *
     * @since 1.0
     */
    @Parameter(property = "exec.mainClass")
    protected String mainClass;

    /**
     * Forces the creation of fork join common pool to avoids the threads to be owned by the isolated thread group
     * and prevent a proper shutdown.
     * If set to zero the default parallelism is used to precreate all threads,
     * if negative it is ignored else the value is the one used to create the fork join threads.
     *
     * @since 3.0.1
     */
    @Parameter(property = "exec.preloadCommonPool", defaultValue = "0")
    protected int preloadCommonPool;

    /**
     * The class arguments.
     *
     * @since 1.0
     */
    @Parameter(property = "exec.arguments")
    protected String[] arguments;

    /**
     * A list of system properties to be passed. Note: as the execution is not forked, some system properties required
     * by the JVM cannot be passed here. Use MAVEN_OPTS or the exec:exec instead. See the user guide for more
     * information.
     *
     * @since 1.0
     */
    @Parameter
    protected AbstractProperty[] systemProperties;

    /**
     * Indicates if mojo should be kept running after the mainclass terminates. Use full for server like apps with
     * daemon threads.
     *
     * @deprecated since 1.1-alpha-1
     * @since 1.0
     */
    @Parameter(property = "exec.keepAlive", defaultValue = "false")
    @Deprecated
    protected boolean keepAlive;

    /**
     * Indicates if the project dependencies should be used when executing the main class.
     *
     * @since 1.1-beta-1
     */
    @Parameter(property = "exec.includeProjectDependencies", defaultValue = "true")
    protected boolean includeProjectDependencies;

    /**
     * Whether to interrupt/join and possibly stop the daemon threads upon quitting. <br/>
     * If this is <code>false</code>, maven does nothing about the daemon threads. When maven has no more work to do,
     * the VM will normally terminate any remaining daemon threads.
     * <p>
     * In certain cases (in particular if maven is embedded), you might need to keep this enabled to make sure threads
     * are properly cleaned up to ensure they don't interfere with subsequent activity. In that case, see
     * {@link #daemonThreadJoinTimeout} and {@link #failOnLingeringThreads} for further tuning.
     * </p>
     *
     * @since 1.1-beta-1
     */
    @Parameter(property = "exec.cleanupDaemonThreads", defaultValue = "true")
    protected boolean cleanupDaemonThreads;

    /**
     * Whether to leave the class loader that runs the main class open after <code>main</code> returns.
     * <p>
     * By default the class loader is closed as soon as the main class and its threads are done. Shutdown hooks and
     * daemon threads that outlive the goal then fail with a <code>NoClassDefFoundError</code> when they load a class
     * for the first time. Set this to <code>true</code> to let them keep loading classes.
     * </p>
     * <p>
     * An open class loader holds on to its jar files and to every class it loaded, for as long as a thread or a hook
     * references it. In a long-lived Maven process such as mvnd, each execution then leaks the loader, its classes and
     * its open file handles, so enable this only when you need it.
     * </p>
     *
     * @since 3.7.0
     */
    @Parameter(property = "exec.keepClassLoaderOpen", defaultValue = "false")
    protected boolean keepClassLoaderOpen;

    /**
     * If set to true the Java class runs in the background and the build continues once it has started. Stop it with
     * the <a href="java-stop-mojo.html">java-stop</a> goal, by default in the <code>post-integration-test</code>
     * phase. If the build ends without that goal, a shutdown hook interrupts the program, waits at most
     * {@link #daemonThreadJoinTimeout} for it and does not wait for its non-daemon threads.
     * <p>
     * Unlike the <code>async</code> parameter of <code>exec:exec</code> this one has its own property, as a build
     * that sets <code>exec.async</code> for a forked process would otherwise also move every <code>exec:java</code>
     * execution into the background, where it needs a stop goal.
     * </p>
     * <p>
     * The system properties of the program and the system exit handling of {@link #blockSystemExit} are those of the
     * whole Maven JVM, so a background program that calls <code>System.exit</code> ends the build unless
     * <code>blockSystemExit</code> is set. The execution id selects the program: two executions that run in the
     * background in one project need different ids, and one project does not see the programs of another.
     * </p>
     *
     * @since 3.8.0
     */
    @Parameter(property = "exec.java.async", defaultValue = "false")
    protected boolean async;

    /**
     * Tells when a program that runs in the background is ready, so that the build waits for it before it goes on.
     * Without it the goal returns as soon as the program is launched. It applies only when {@link #async} is
     * <code>true</code>. The address checks use the JVM's own proxy settings (<code>http.proxyHost</code> and
     * <code>http.nonProxyHosts</code>), not the proxies of <code>settings.xml</code>; the JVM does not proxy
     * <code>localhost</code> by default. It is one of:
     * <ul>
     *     <li><code>tcp://host:port</code>: ready once a connection to the port opens.</li>
     *     <li><code>http://host:port/path</code> or <code>https://...</code>: ready once a GET request answers with
     *         a 2xx status.</li>
     *     <li>a script, when {@link #asyncStartCheckScriptLanguage} is set: ready once the script evaluates to
     *         <code>true</code>.</li>
     * </ul>
     * The check is polled every {@link #asyncStartCheckPollInterval} milliseconds, for at most
     * {@link #asyncStartTimeout} milliseconds. The goal fails, and stops the program, when the time is up, when the
     * program throws, or when it ends before it is ready.
     *
     * @since 3.8.0
     */
    @Parameter(property = "exec.asyncStartCheck")
    protected String asyncStartCheck;

    /**
     * The JSR-223 language name that turns {@link #asyncStartCheck} into a script, such as <code>groovy</code>. There
     * is no default, because the JDK ships no script engine since Java 15: add an implementation of the language as a
     * dependency of the plugin. The script must evaluate to a boolean.
     *
     * @since 3.8.0
     */
    @Parameter(property = "exec.asyncStartCheckScriptLanguage")
    protected String asyncStartCheckScriptLanguage;

    /**
     * The time in milliseconds between two runs of the {@link #asyncStartCheck}.
     *
     * @since 3.8.0
     */
    @Parameter(property = "exec.asyncStartCheckPollInterval", defaultValue = "500")
    protected long asyncStartCheckPollInterval;

    /**
     * The longest time in milliseconds to wait for the {@link #asyncStartCheck} to succeed. It must be positive: the
     * wait is always bounded. A check that succeeds only after this time fails the goal as well.
     *
     * @since 3.8.0
     */
    @Parameter(property = "exec.asyncStartTimeout", defaultValue = "60000")
    protected long asyncStartTimeout;

    @Parameter(defaultValue = "${mojoExecution}", readonly = true)
    private MojoExecution mojoExecution;

    /**
     * This defines the number of milliseconds to wait for daemon threads to quit following their interruption.<br/>
     * This is only taken into account if {@link #cleanupDaemonThreads} is <code>true</code>. A value &lt;=0 means to
     * not timeout (i.e. wait indefinitely for threads to finish). Following a timeout, a warning will be logged.
     * <p>
     * Note: properly coded threads <i>should</i> terminate upon interruption but some threads may prove problematic: as
     * the VM does interrupt daemon threads, some code may not have been written to handle interruption properly. For
     * example java.util.Timer is known to not handle interruptions in JDK &lt;= 1.6. So it is not possible for us to
     * infinitely wait by default otherwise maven could hang. A sensible default value has been chosen, but this default
     * value <i>may change</i> in the future based on user feedback.
     * </p>
     * <p>
     * A program that runs in the background ({@link #async}) is always interrupted when it is stopped, and the stop
     * never waits unbounded: a value &lt;=0 means 15000 there.
     * </p>
     *
     * @since 1.1-beta-1
     */
    @Parameter(property = "exec.daemonThreadJoinTimeout", defaultValue = "15000")
    protected long daemonThreadJoinTimeout;

    /**
     * Has no effect. The JDK no longer supports stopping a thread ({@code Thread.stop()} was removed), so the plugin
     * never stops one. A thread that is still alive after the interruption and the {@link #daemonThreadJoinTimeout}
     * is logged with its name and stack trace; use {@link #failOnLingeringThreads} to fail the build instead.
     *
     * @since 1.1-beta-1
     * @deprecated has no effect; see {@link #failOnLingeringThreads}
     */
    @Deprecated
    @Parameter(property = "exec.stopUnresponsiveDaemonThreads", defaultValue = "false")
    protected boolean stopUnresponsiveDaemonThreads;

    /**
     * Whether to fail with a {@link MojoExecutionException} when a thread of the program is still alive after it was
     * interrupted and {@link #daemonThreadJoinTimeout} has passed. The message names the threads; their stack traces
     * are logged as warnings either way. Without {@link #async} this is only taken into account if
     * {@link #cleanupDaemonThreads} is <code>true</code>. A program that runs in the background ({@link #async}) is
     * always interrupted when it is stopped, so there it always applies: the <code>java-stop</code> goal fails after
     * the program has been cleaned up.
     *
     * @since 3.8.0
     */
    @Parameter(property = "exec.failOnLingeringThreads", defaultValue = "false")
    protected boolean failOnLingeringThreads;

    protected Properties originalSystemProperties;

    private AsyncJavaProgram.SystemPropertyChanges asyncSystemProperties;

    /**
     * Additional elements to be appended to the classpath.
     *
     * @since 1.3
     */
    @Parameter
    protected List<String> additionalClasspathElements;

    /**
     * List of file to exclude from the classpath.
     * It matches the jar name, for example {@code slf4j-simple-1.7.30.jar}.
     *
     * @since 3.0.1
     */
    @Parameter
    protected List<String> classpathFilenameExclusions;

    /**
     * Additional packages to load from the jvm even if a classpath dependency matches.
     *
     * @since 3.5.0
     */
    @Parameter
    protected List<String> forcedJvmPackages;

    /**
     * Additional packages to NOT load from the jvm even if it is in a flat classpath.
     * Can enable to reproduce a webapp behavior for example where library is loaded over the JVM.
     *
     * @since 3.5.0
     */
    @Parameter
    protected List<String> excludedJvmPackages;

    /**
     * Whether to try and prohibit the called Java program from terminating the JVM (and with it the whole Maven build)
     * by calling {@link System#exit(int)}. When active, loaded classes will replace this call by a custom callback.
     * In case of an exit code 0 (OK), it will simply log the fact that {@link System#exit(int)} was called.
     * Otherwise, it will throw a {@link SystemExitException}, failing the Maven goal as if the called Java code itself
     * had exited with an exception.
     * This way, the error is propagated without terminating the whole Maven JVM. In previous versions, users
     * had to use the {@code exec} instead of the {@code java} goal in such cases, which now with this option is no
     * longer necessary.
     *
     * @since 3.2.0
     */
    @Parameter(property = "exec.blockSystemExit", defaultValue = "false")
    protected boolean blockSystemExit;

    // todo: for maven4 move to Lookup instead
    protected final PlexusContainer container;

    @Inject
    protected AbstractExecJavaBase(RepositorySystem repositorySystem, PlexusContainer container) {
        super(repositorySystem);
        this.container = Objects.requireNonNull(container);
    }

    /**
     * Execute goal.
     *
     * @throws MojoExecutionException execution of the main class or one of the threads it generated failed.
     * @throws MojoFailureException something bad happened...
     */
    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (isSkip()) {
            getLog().info("skipping execute as per configuration");
            return;
        }

        if (stopUnresponsiveDaemonThreads) {
            getLog().warn("The parameter stopUnresponsiveDaemonThreads has no effect: the JDK no longer supports"
                    + " stopping threads, so no thread is stopped. Remove it, or set failOnLingeringThreads to fail"
                    + " the build when a thread does not finish.");
        }

        mainClass = resolveMainClass();

        if (null == arguments) {
            arguments = new String[0];
        }

        if (getLog().isDebugEnabled()) {
            StringBuilder msg = new StringBuilder("Invoking : ");
            msg.append(mainClass);
            msg.append(".main(");
            for (int i = 0; i < arguments.length; i++) {
                if (i > 0) {
                    msg.append(", ");
                }
                msg.append(arguments[i]);
            }
            msg.append(")");
            getLog().debug(msg);
        }

        AsyncStartCheck startCheck = null;
        if (async) {
            if (asyncStartTimeout <= 0) {
                throw new MojoExecutionException("asyncStartTimeout must be positive, but it is " + asyncStartTimeout);
            }
            if (asyncStartCheckPollInterval <= 0) {
                throw new MojoExecutionException(
                        "asyncStartCheckPollInterval must be positive, but it is " + asyncStartCheckPollInterval);
            }
            if (asyncStartCheck != null) {
                startCheck = AsyncStartCheck.create(asyncStartCheck, asyncStartCheckScriptLanguage);
            }
            AsyncJavaProgram.checkNotRunning(getPluginContextMap(), getAsyncExecutionId());
        }

        if (preloadCommonPool >= 0) {
            preloadCommonPool();
        }

        IsolatedThreadGroup threadGroup = new IsolatedThreadGroup(mainClass /* name */);
        Thread bootstrapThread = new Thread( // TODO: drop this useless thread 99% of the time
                threadGroup,
                () -> {
                    int sepIndex = mainClass.indexOf('/');

                    final String bootClassName;
                    if (sepIndex >= 0) {
                        bootClassName = mainClass.substring(sepIndex + 1);
                    } else {
                        bootClassName = mainClass;
                    }

                    try {
                        if (sepIndex >= 0) {
                            final String moduleName = mainClass.substring(0, sepIndex);
                            doExecModulePath(moduleName, bootClassName);
                        } else {
                            doExecClassLoader(bootClassName);
                        }
                    } catch (IllegalAccessException | NoSuchMethodException | NoSuchMethodError e) { // just pass it on
                        Thread.currentThread()
                                .getThreadGroup()
                                .uncaughtException(
                                        Thread.currentThread(),
                                        new Exception(
                                                "The specified mainClass doesn't contain a main method with appropriate signature.",
                                                e));
                    } catch (InvocationTargetException e) {
                        // use the cause if available to improve the plugin execution output
                        Throwable exceptionToReport = e.getCause() != null ? e.getCause() : e;
                        // Special handling for SystemExitException
                        if (exceptionToReport instanceof SystemExitException) {
                            SystemExitException systemExitException = (SystemExitException) exceptionToReport;
                            if (systemExitException.getExitCode() != 0) {
                                getLog().error(systemExitException.getMessage());
                                throw systemExitException;
                            } else {
                                getLog().info(systemExitException.getMessage());
                            }
                        } else {
                            Thread.currentThread()
                                    .getThreadGroup()
                                    .uncaughtException(Thread.currentThread(), exceptionToReport);
                        }
                    } catch (SystemExitException systemExitException) {
                        if (systemExitException.getExitCode() != 0) {
                            getLog().error(systemExitException.getMessage());
                            throw systemExitException;
                        } else {
                            getLog().info(systemExitException.getMessage());
                        }
                    } catch (Throwable e) { // just pass it on
                        Thread.currentThread().getThreadGroup().uncaughtException(Thread.currentThread(), e);
                    }
                },
                mainClass + ".main()");
        URLClassLoader classLoader = getClassLoader(); // TODO: enable to cache accross executions
        bootstrapThread.setContextClassLoader(classLoader);
        // A new thread inherits the daemon status of its creator. When the build runs in a daemon thread, such as
        // a ForkJoinPool worker in an IDE, joinNonDaemonThreads would skip this thread and return at once.
        bootstrapThread.setDaemon(false);
        setSystemProperties();

        bootstrapThread.start();
        if (!async) {
            terminate(threadGroup, classLoader);
        } else {
            AsyncJavaProgram program = new AsyncJavaProgram(
                    getAsyncExecutionId(), this, threadGroup, bootstrapThread, classLoader, asyncSystemProperties);
            program.register(getPluginContextMap());
            awaitReady(program, startCheck);
        }

        registerSourceRoots();
    }

    /**
     * Waits until the program that runs in the background is ready. When it cannot become ready the program is
     * stopped, so that nothing is left behind, and the goal fails.
     */
    private void awaitReady(AsyncJavaProgram program, AsyncStartCheck startCheck) throws MojoExecutionException {
        if (startCheck == null) {
            getLog().info("The Java class runs in the background. Stop it with exec:java-stop.");
            return;
        }
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(asyncStartTimeout);
        boolean interruptedWhileWaiting = false;
        try {
            while (true) {
                Throwable failure = program.getFailure();
                if (failure != null) {
                    throw new MojoExecutionException(
                            "The Java class failed before it was ready. " + failure.getMessage(), failure);
                }
                // a check that succeeds only after the deadline is too late: the timeout below fails the goal
                if (startCheck.isReady() && deadline - System.nanoTime() > 0) {
                    getLog().info("The Java class is ready. Stop it with exec:java-stop.");
                    return;
                }
                if (!program.isAlive()) {
                    // it may have thrown just after the failure was read above
                    failure = program.getFailure();
                    if (failure != null) {
                        throw new MojoExecutionException(
                                "The Java class failed before it was ready. " + failure.getMessage(), failure);
                    }
                    throw new MojoExecutionException("The Java class ended before it was ready");
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    IOException lastFailure = startCheck.getLastFailure();
                    throw new MojoExecutionException(
                            "The Java class was not ready after " + asyncStartTimeout + " ms, as asyncStartCheck '"
                                    + asyncStartCheck + "' says"
                                    + (lastFailure == null ? "" : ". The last attempt failed with " + lastFailure),
                            lastFailure);
                }
                getLog().info("The Java class is not yet ready. Waiting ...");
                if (startCheck.getLastFailure() != null) {
                    getLog().debug("The last start check attempt failed: " + startCheck.getLastFailure());
                }
                try {
                    Thread.sleep(Math.min(asyncStartCheckPollInterval, TimeUnit.NANOSECONDS.toMillis(remaining) + 1));
                } catch (InterruptedException e) {
                    interruptedWhileWaiting = true; // the flag is set again once the program is stopped
                    throw new MojoExecutionException("Interrupted while waiting for the Java class to be ready", e);
                }
            }
        } catch (MojoExecutionException | RuntimeException e) {
            // a set flag would make the joins of the stop return at once, leaving threads behind
            boolean interrupted = Thread.interrupted() || interruptedWhileWaiting;
            try {
                program.abort(getPluginContextMap());
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            throw e;
        }
    }

    /**
     * @return the id that tells the programs of one project apart: the id of the execution, which is
     *         <code>default-cli</code> on the command line
     */
    private String getAsyncExecutionId() {
        return mojoExecution != null && mojoExecution.getExecutionId() != null
                ? mojoExecution.getExecutionId()
                : "default";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getPluginContextMap() {
        Map<String, Object> context = getPluginContext();
        if (context == null) {
            context = new HashMap<>();
            setPluginContext(context);
        }
        return context;
    }

    /**
     * Waits for the program to finish and cleans up. Only used when the program is not asynchronous.
     */
    private void terminate(IsolatedThreadGroup threadGroup, URLClassLoader classLoader) throws MojoExecutionException {
        joinNonDaemonThreads(threadGroup);
        // It's plausible that spontaneously a non-daemon thread might be created as we try and shut down,
        // but it's too late since the termination condition (only daemon threads) has been triggered.
        if (keepAlive) {
            getLog().warn(
                            "Warning: keepAlive is now deprecated and obsolete. Do you need it? Please comment on MEXEC-6.");
            waitFor(0);
        }

        List<Thread> lingering = Collections.emptyList();
        if (cleanupDaemonThreads) {

            lingering = interruptAndJoin(threadGroup, daemonThreadJoinTimeout);

            try {
                threadGroup.destroy();
            } catch (RuntimeException | Error /* missing method in future java version */ e) {
                getLog().warn("Couldn't destroy threadgroup " + threadGroup, e);
            }
        }

        if (classLoader != null && !keepClassLoaderOpen) {
            try {
                classLoader.close();
            } catch (IOException e) {
                getLog().error(e.getMessage(), e);
            }
        }

        if (originalSystemProperties != null) {
            System.setProperties(originalSystemProperties);
        }

        synchronized (threadGroup) {
            if (threadGroup.uncaughtException != null) {
                throw new MojoExecutionException(
                        "An exception occurred while executing the Java class. "
                                + threadGroup.uncaughtException.getMessage(),
                        threadGroup.uncaughtException);
            }
        }
        failOnLingering(lingering, daemonThreadJoinTimeout, "the Java program (" + mainClass + ")");
    }

    /**
     * @return the configured main class, or the <code>Main-Class</code> manifest entry of the executable dependency
     *         when no main class is configured
     * @throws MojoExecutionException if there is no main class to run
     */
    private String resolveMainClass() throws MojoExecutionException {
        if (mainClass != null && !mainClass.trim().isEmpty()) {
            return mainClass;
        }
        if (executableDependency == null) {
            throw new MojoExecutionException("The parameter 'mainClass' is missing or invalid");
        }

        File file = findExecutableArtifact().getFile();
        String fromManifest = null;
        try {
            if (file != null && file.isDirectory()) {
                File manifestFile = new File(file, JarFile.MANIFEST_NAME);
                if (manifestFile.isFile()) {
                    try (InputStream in = Files.newInputStream(manifestFile.toPath())) {
                        fromManifest = new Manifest(in).getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
                    }
                }
            } else if (file != null && file.isFile()) {
                try (JarFile jar = new JarFile(file)) {
                    Manifest manifest = jar.getManifest();
                    if (manifest != null) {
                        fromManifest = manifest.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
                    }
                }
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot read the manifest of the executableDependency " + file, e);
        }

        if (fromManifest == null || fromManifest.trim().isEmpty()) {
            throw new MojoExecutionException("The parameter 'mainClass' is not set and the executableDependency "
                    + executableDependency + " has no Main-Class entry in its manifest (" + file + ")");
        }
        getLog().debug("Using the Main-Class " + fromManifest.trim() + " of the executableDependency " + file);
        return fromManifest.trim();
    }

    protected void doExecClassLoader(final String bootClassName) throws Throwable {
        Class<?> bootClass = Thread.currentThread().getContextClassLoader().loadClass(bootClassName);
        executeMainMethod(bootClass);
    }

    /**
     * Execute using module path (Java 9+ JPMS).
     * Subclasses must implement this method to provide version-specific module path execution.
     *
     * @param moduleName the module name
     * @param bootClassName the fully qualified class name
     * @throws Throwable if execution fails
     */
    protected abstract void doExecModulePath(final String moduleName, final String bootClassName) throws Throwable;

    /**
     * Execute the main method. Subclasses may override to provide version-specific behavior
     * (e.g., Module opening logic for Java 9+).
     *
     * @param bootClass the class containing the main method
     * @throws Throwable if execution fails
     */
    protected void executeMainMethod(Class<?> bootClass) throws Throwable {
        // Try static main(String[] args) - highest priority (JEP 445)
        java.lang.reflect.Method staticMainArgs = findMethod(bootClass, "main", true, new Class<?>[] {String[].class});
        if (staticMainArgs != null) {
            staticMainArgs.setAccessible(true);
            staticMainArgs.invoke(null, (Object) arguments);
            return;
        }

        // Try static main() - JEP 445
        java.lang.reflect.Method staticMainNoArgs = findMethod(bootClass, "main", true, new Class<?>[0]);
        if (staticMainNoArgs != null) {
            staticMainNoArgs.setAccessible(true);
            staticMainNoArgs.invoke(null);
            return;
        }

        // Try instance main(String[] args) - JEP 445
        java.lang.reflect.Method instanceMainArgs =
                findMethod(bootClass, "main", false, new Class<?>[] {String[].class});
        if (instanceMainArgs != null) {
            instanceMainArgs.setAccessible(true);
            instanceMainArgs.invoke(newInstance(bootClass), (Object) arguments);
            return;
        }

        // Try instance main() - JEP 445
        java.lang.reflect.Method instanceMainNoArgs = findMethod(bootClass, "main", false, new Class<?>[0]);
        if (instanceMainNoArgs != null) {
            instanceMainNoArgs.setAccessible(true);
            instanceMainNoArgs.invoke(newInstance(bootClass));
            return;
        }

        if (Runnable.class.isAssignableFrom(bootClass)) {
            doRun(bootClass);
            return;
        }

        throw new NoSuchMethodException("No suitable main method found for " + bootClass + ", and not Runnable");
    }

    /**
     * Finds a method with the given name, parameter types, and static modifier requirement.
     * Searches the class hierarchy including inherited methods.
     * Only matches methods with void return type (for JSR-512 compliance).
     *
     * @param clazz the class to search
     * @param methodName the method name
     * @param isStatic whether the method should be static
     * @param parameterTypes the parameter types
     * @return the matching method, or null if not found
     */
    protected java.lang.reflect.Method findMethod(
            Class<?> clazz, String methodName, boolean isStatic, Class<?>[] parameterTypes) {
        Class<?> currentClass = clazz;
        while (currentClass != null) {
            try {
                java.lang.reflect.Method method = currentClass.getDeclaredMethod(methodName, parameterTypes);
                boolean methodIsStatic = Modifier.isStatic(method.getModifiers());
                // Check if static modifier matches requirement and return type is void
                if (methodIsStatic == isStatic && method.getReturnType() == void.class) {
                    return method;
                }
            } catch (NoSuchMethodException e) {
                // Method not found in this class, continue to superclass
            }
            currentClass = currentClass.getSuperclass();
        }
        return null;
    }

    protected Object newInstance(final Class<?> bootClass)
            throws InvocationTargetException, InstantiationException, IllegalAccessException, NoSuchMethodException {
        final Constructor<?> constructor = bootClass.getDeclaredConstructor();
        if ((constructor.getModifiers() & Modifier.PRIVATE) != 0) {
            throw new NoSuchMethodException("No public constructor found for " + bootClass);
        }
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    protected void doRun(final Class<?> bootClass)
            throws InstantiationException, IllegalAccessException, InvocationTargetException, NoSuchMethodException {
        final Class<? extends Runnable> runnableClass = bootClass.asSubclass(Runnable.class);
        final Constructor<? extends Runnable> constructor = Stream.of(runnableClass.getDeclaredConstructors())
                .map(i -> (Constructor<? extends Runnable>) i)
                .filter(i -> Modifier.isPublic(i.getModifiers()))
                .max(Comparator.<Constructor<? extends Runnable>, Integer>comparing(Constructor::getParameterCount))
                .orElseThrow(() -> new IllegalArgumentException("No public constructor found for " + bootClass));
        if (getLog().isDebugEnabled()) {
            getLog().debug("Using constructor " + constructor);
        }

        Runnable runnable;
        try { // todo: enhance that but since injection API is being defined at mvn4 level it is
            // good enough
            final Object[] args = Stream.of(constructor.getParameters())
                    .map(param -> {
                        try {
                            return lookupParam(param);
                        } catch (final ComponentLookupException e) {
                            getLog().error(e.getMessage(), e);
                            throw new IllegalStateException(e);
                        }
                    })
                    .toArray(Object[]::new);
            constructor.setAccessible(true);
            runnable = constructor.newInstance(args);
        } catch (final RuntimeException re) {
            if (getLog().isDebugEnabled()) {
                getLog().debug(
                                "Can't inject " + runnableClass + "': " + re.getMessage() + ", will ignore injections",
                                re);
            }
            final Constructor<? extends Runnable> declaredConstructor = runnableClass.getDeclaredConstructor();
            declaredConstructor.setAccessible(true);
            runnable = declaredConstructor.newInstance();
        }
        runnable.run();
    }

    protected Object lookupParam(final java.lang.reflect.Parameter param) throws ComponentLookupException {
        final String name = param.getName();
        switch (name) {
            case "systemProperties": // Properties
                return getSession().getSystemProperties();
            case "systemPropertiesUpdater": // BiConsumer<String, String>
                return propertiesUpdater(getSession().getSystemProperties());
            case "userProperties": // Properties
                return getSession().getUserProperties();
            case "userPropertiesUpdater": // BiConsumer<String, String>
                return propertiesUpdater(getSession().getUserProperties());
            case "projectProperties": // Properties
                return project.getProperties();
            case "projectPropertiesUpdater": // BiConsumer<String, String>
                return propertiesUpdater(project.getProperties());
            case "highestVersionResolver": // Function<String, String>
                return resolveVersion(VersionRangeResult::getHighestVersion);
            case "session": // MavenSession
                return getSession();
            case "container": // PlexusContainer
                return container;
            default: // Any
                return lookup(param, name);
        }
    }

    protected Object lookup(final java.lang.reflect.Parameter param, final String name)
            throws ComponentLookupException {
        // try injecting a real instance but loose coupled - will use reflection
        if (param.getType() == Object.class && name.contains("_")) {
            final ClassLoader loader = Thread.currentThread().getContextClassLoader();

            try {
                final int hintIdx = name.indexOf("__hint_");
                if (hintIdx > 0) {
                    final String hint = name.substring(hintIdx + "__hint_".length());
                    final String typeName = name.substring(0, hintIdx).replace('_', '.');
                    return container.lookup(loader.loadClass(typeName), hint);
                }

                final String typeName = name.replace('_', '.');
                return container.lookup(loader.loadClass(typeName));
            } catch (final ClassNotFoundException cnfe) {
                if (getLog().isDebugEnabled()) {
                    getLog().debug("Can't load param (" + name + "): " + cnfe.getMessage(), cnfe);
                }
                // let's try to lookup object, unlikely but not impossible
            }
        }

        // just lookup by type
        return container.lookup(param.getType());
    }

    protected Function<String, String> resolveVersion(final Function<VersionRangeResult, Object> fn) {
        return ga -> {
            final int sep = ga.indexOf(':');
            if (sep < 0) {
                throw new IllegalArgumentException("Invalid groupId:artifactId argument: '" + ga + "'");
            }

            final org.eclipse.aether.artifact.Artifact artifact = new DefaultArtifact(ga + ":[0,)");
            final VersionRangeRequest rangeRequest = new VersionRangeRequest();
            rangeRequest.setArtifact(artifact);
            try {
                if (includePluginDependencies && includeProjectDependencies) {
                    rangeRequest.setRepositories(Stream.concat(
                                    project.getRemoteProjectRepositories().stream(),
                                    project.getRemotePluginRepositories().stream())
                            .distinct()
                            .collect(toList()));
                } else if (includePluginDependencies) {
                    rangeRequest.setRepositories(project.getRemotePluginRepositories());
                } else if (includeProjectDependencies) {
                    rangeRequest.setRepositories(project.getRemoteProjectRepositories());
                }
                final VersionRangeResult rangeResult =
                        repositorySystem.resolveVersionRange(getSession().getRepositorySession(), rangeRequest);
                return String.valueOf(fn.apply(rangeResult));
            } catch (final VersionRangeResolutionException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    protected BiConsumer<String, String> propertiesUpdater(final Properties props) {
        return (k, v) -> {
            if (v == null) {
                props.remove(k);
            } else {
                props.setProperty(k, v);
            }
        };
    }

    /**
     * To avoid the exec:java to consider common pool threads leaked, let's pre-create them.
     */
    protected void preloadCommonPool() {
        try {
            // ensure common pool exists in the jvm
            final ExecutorService es = ForkJoinPool.commonPool();
            final int max = preloadCommonPool > 0 ? preloadCommonPool : ForkJoinPool.getCommonPoolParallelism();
            final CountDownLatch preLoad = new CountDownLatch(1);
            for (int i = 0; i < max; i++) {
                es.submit(() -> {
                    try {
                        preLoad.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            preLoad.countDown();
        } catch (final Exception e) {
            getLog().debug(e.getMessage() + ", skipping commonpool earger init");
        }
    }

    /**
     * a ThreadGroup to isolate execution and collect exceptions.
     */
    class IsolatedThreadGroup extends ThreadGroup {
        private Throwable uncaughtException; // synchronize access to this

        public IsolatedThreadGroup(String name) {
            super(name);
        }

        synchronized Throwable getUncaughtException() {
            return uncaughtException;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable throwable) {
            if (throwable instanceof ThreadDeath) {
                return; // harmless
            }
            delegateToUserHandler(thread, throwable);
            synchronized (this) {
                if (uncaughtException == null) // only remember the first one
                {
                    uncaughtException = throwable; // will be reported eventually
                }
            }
            getLog().warn(throwable);
        }

        /**
         * Gives the handler the executed program set (on the thread, else the default one) a chance to see the
         * exception, as it would see it outside of the plugin. A thread without its own handler reports to its
         * thread group, which is this one, so that case is skipped to avoid calling ourselves.
         */
        private void delegateToUserHandler(Thread thread, Throwable throwable) {
            Thread.UncaughtExceptionHandler handler = thread.getUncaughtExceptionHandler();
            if (handler == null || handler == this) {
                handler = Thread.getDefaultUncaughtExceptionHandler();
            }
            if (handler == null || handler == this) {
                return;
            }
            try {
                handler.uncaughtException(thread, throwable);
            } catch (Throwable t) {
                // like the JVM, ignore what the handler throws
                getLog().debug("The uncaught exception handler " + handler + " threw " + t);
            }
        }
    }

    protected void joinNonDaemonThreads(ThreadGroup threadGroup) {
        boolean foundNonDaemon;
        do {
            foundNonDaemon = false;
            Collection<Thread> threads = getActiveThreads(threadGroup);
            for (Thread thread : threads) {
                if (thread.isDaemon()) {
                    continue;
                }
                foundNonDaemon = true; // try again; maybe more threads were created while we were busy
                joinThread(thread, 0);
            }
        } while (foundNonDaemon);
    }

    protected void joinThread(Thread thread, long timeoutMsecs) {
        try {
            getLog().debug("joining on thread " + thread);
            thread.join(timeoutMsecs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // good practice if don't throw
            getLog().warn("interrupted while joining against thread " + thread, e); // not expected!
        }
        if (thread.isAlive()) // generally abnormal
        {
            getLog().warn("thread " + thread + " was interrupted but is still alive after waiting at least "
                    + timeoutMsecs + "msecs");
        }
    }

    /**
     * @param threadGroup the group
     * @deprecated no longer called by the plugin, overriding it has no effect
     */
    @Deprecated
    protected void terminateThreads(ThreadGroup threadGroup) {
        terminateThreads(threadGroup, daemonThreadJoinTimeout);
    }

    /**
     * Interrupts the threads of the group and waits for them.
     *
     * @param threadGroup the group
     * @param joinTimeout the number of milliseconds to wait for all of them, <code>&lt;=0</code> to wait without
     *                    limit
     * @deprecated no longer called by the plugin, overriding it has no effect
     */
    @Deprecated
    protected void terminateThreads(ThreadGroup threadGroup, long joinTimeout) {
        interruptAndJoin(threadGroup, joinTimeout);
    }

    /**
     * Interrupts the threads of the group and waits for them.
     *
     * @param threadGroup the group
     * @param joinTimeout the number of milliseconds to wait for all of them, <code>&lt;=0</code> to wait without
     *                    limit
     * @return the threads that are still alive despite the interruption, with a warning logged for each
     */
    List<Thread> interruptAndJoin(ThreadGroup threadGroup, long joinTimeout) {
        long startTime = System.currentTimeMillis();
        Set<Thread> uncooperativeThreads = new HashSet<>(); // these were not responsive to interruption
        for (Collection<Thread> threads = getActiveThreads(threadGroup);
                !threads.isEmpty();
                threads = getActiveThreads(threadGroup), threads.removeAll(uncooperativeThreads)) {
            // Interrupt all threads we know about as of this instant (harmless if spuriously went dead (! isAlive())
            // or if something else interrupted it ( isInterrupted() ).
            for (Thread thread : threads) {
                getLog().debug("interrupting thread " + thread);
                thread.interrupt();
            }
            // Now join with a timeout
            for (Thread thread : threads) {
                if (!thread.isAlive()) {
                    continue; // and, presumably it won't show up in getActiveThreads() next iteration
                }
                if (joinTimeout <= 0) {
                    joinThread(thread, 0); // waits until not alive; no timeout
                    continue;
                }
                long timeout = joinTimeout - (System.currentTimeMillis() - startTime);
                if (timeout > 0) {
                    joinThread(thread, timeout);
                }
                if (!thread.isAlive()) {
                    continue;
                }
                uncooperativeThreads.add(thread); // ensure we don't process again
            }
        }
        List<Thread> lingering = new ArrayList<>();
        for (Thread thread : uncooperativeThreads) {
            if (thread.isAlive()) {
                lingering.add(thread);
                getLog().warn("thread " + thread + " will linger despite being asked to die via interruption"
                        + stackTraceOf(thread));
            }
        }
        if (!lingering.isEmpty()) {
            getLog().warn("NOTE: " + lingering.size() + " thread(s) did not finish despite being asked to"
                    + " via interruption. This is not a problem with exec:java, it is a problem with the running code."
                    + " Although not serious, it should be remedied.");
        } else {
            int activeCount = threadGroup.activeCount();
            if (activeCount != 0) {
                // TODO this may be nothing; continue on anyway; perhaps don't even log in future
                Thread[] threadsArray = new Thread[1];
                threadGroup.enumerate(threadsArray);
                getLog().debug("strange; " + activeCount + " thread(s) still active in the group " + threadGroup
                        + " such as " + threadsArray[0]);
            }
        }
        return lingering;
    }

    private static String stackTraceOf(Thread thread) {
        StringBuilder trace = new StringBuilder();
        for (StackTraceElement element : thread.getStackTrace()) {
            trace.append(System.lineSeparator()).append("\tat ").append(element);
        }
        return trace.toString();
    }

    /**
     * @param lingering the threads that outlived the interruption
     * @param timeout the number of milliseconds that was waited for them
     * @param program what ran them, for the message
     * @throws MojoExecutionException naming the threads, if {@link #failOnLingeringThreads} is set and there are any
     */
    void failOnLingering(List<Thread> lingering, long timeout, String program) throws MojoExecutionException {
        if (failOnLingeringThreads && !lingering.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (Thread thread : lingering) {
                names.append(names.length() == 0 ? "" : ", ")
                        .append('\'')
                        .append(thread.getName())
                        .append('\'');
            }
            throw new MojoExecutionException(lingering.size() + " thread(s) of " + program + " did not finish within "
                    + timeout + " ms despite being interrupted: " + names);
        }
    }

    protected Collection<Thread> getActiveThreads(ThreadGroup threadGroup) {
        // Recent JDKs list a group from a snapshot of all threads. A thread that starts another one and ends before the
        // snapshot is read hides the new one, which the second listing has. The result may hold threads that ended.
        Collection<Thread> threads = new LinkedHashSet<>(listThreads(threadGroup));
        threads.addAll(listThreads(threadGroup));
        return threads; // note: result should be modifiable
    }

    private static Collection<Thread> listThreads(ThreadGroup threadGroup) {
        Thread[] threads = new Thread[threadGroup.activeCount()];
        int numThreads = threadGroup.enumerate(threads);
        Collection<Thread> result = new ArrayList<>(numThreads);
        for (int i = 0; i < threads.length && threads[i] != null; i++) {
            result.add(threads[i]);
        }
        return result;
    }

    /**
     * Pass any given system properties to the java system properties.
     */
    protected void setSystemProperties() {
        if (systemProperties == null) {
            return;
        }
        if (async) {
            // the program outlives this goal, so other programs and mojos change the properties meanwhile: only
            // what this one sets is undone, and only while it still holds the value this one set
            asyncSystemProperties = new AsyncJavaProgram.SystemPropertyChanges();
            if (Stream.of(systemProperties).anyMatch(ProjectProperties.class::isInstance)) {
                for (String name : project.getProperties().stringPropertyNames()) {
                    asyncSystemProperties.set(name, project.getProperties().getProperty(name));
                }
            }
            for (AbstractProperty systemProperty : systemProperties) {
                if (systemProperty instanceof Property) {
                    Property prop = (Property) systemProperty;
                    asyncSystemProperties.set(prop.getKey(), prop.getValue() == null ? "" : prop.getValue());
                }
            }
            return;
        }

        // copy otherwise the restore phase does nothing
        originalSystemProperties = new Properties();
        originalSystemProperties.putAll(System.getProperties());

        if (Stream.of(systemProperties).anyMatch(ProjectProperties.class::isInstance)) {
            System.getProperties().putAll(project.getProperties());
        }

        for (AbstractProperty systemProperty : systemProperties) {
            if (!(systemProperty instanceof Property)) {
                continue;
            }

            Property prop = (Property) systemProperty;
            String value = prop.getValue();
            System.setProperty(prop.getKey(), value == null ? "" : value);
        }
    }

    /**
     * Set up a classloader for the execution of the main class.
     *
     * @return the classloader
     * @throws MojoExecutionException if a problem happens
     */
    protected URLClassLoader getClassLoader() throws MojoExecutionException {
        List<Path> classpathURLs = new ArrayList<>();
        this.addRelevantPluginDependenciesToClasspath(classpathURLs);
        this.addRelevantProjectDependenciesToClasspath(classpathURLs);
        this.addAdditionalClasspathElements(classpathURLs);
        try {
            return URLClassLoaderBuilder.builder()
                    .setLogger(getLog())
                    .setPaths(classpathURLs)
                    .setExclusions(classpathFilenameExclusions)
                    .setForcedJvmPackages(forcedJvmPackages)
                    .setExcludedJvmPackages(excludedJvmPackages)
                    .withTransformers(blockSystemExit)
                    .build();
        } catch (NullPointerException | IOException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    protected void addAdditionalClasspathElements(List<Path> path) {
        if (additionalClasspathElements != null) {
            for (String classPathElement : additionalClasspathElements) {
                Path file = Paths.get(classPathElement);
                if (!file.isAbsolute()) {
                    file = project.getBasedir().toPath().resolve(file);
                }
                getLog().debug("Adding additional classpath element: " + file + " to classpath");
                path.add(file);
            }
        }
    }

    /**
     * Add any relevant project dependencies to the classpath. Indirectly takes includePluginDependencies and
     * ExecutableDependency into consideration.
     *
     * @param path classpath of {@link java.net.URL} objects
     * @throws MojoExecutionException if a problem happens
     */
    protected void addRelevantPluginDependenciesToClasspath(List<Path> path) throws MojoExecutionException {
        if (hasCommandlineArgs()) {
            arguments = parseCommandlineArgs();
        }

        for (Artifact classPathElement : this.determineRelevantPluginDependencies()) {
            getLog().debug("Adding plugin dependency artifact: " + classPathElement.getArtifactId() + " to classpath");
            path.add(classPathElement.getFile().toPath());
        }
    }

    /**
     * Add any relevant project dependencies to the classpath. Takes includeProjectDependencies into consideration.
     *
     * @param path classpath of {@link java.net.URL} objects
     */
    protected void addRelevantProjectDependenciesToClasspath(List<Path> path) {
        if (this.includeProjectDependencies) {
            getLog().debug("Project Dependencies will be included.");

            List<Artifact> artifacts = new ArrayList<>();
            List<Path> theClasspathFiles = new ArrayList<>();

            collectProjectArtifactsAndClasspath(artifacts, theClasspathFiles);

            for (Path classpathFile : theClasspathFiles) {
                getLog().debug("Adding to classpath : " + classpathFile);
                path.add(classpathFile);
            }

            for (Artifact classPathElement : artifacts) {
                getLog().debug("Adding project dependency artifact: " + classPathElement.getArtifactId()
                        + " to classpath");
                path.add(classPathElement.getFile().toPath());
            }
        } else {
            getLog().debug("Project Dependencies will be excluded.");
        }
    }

    /**
     * Stop program execution for nn millis.
     *
     * @param millis the number of millis-seconds to wait for, <code>0</code> stops program forever.
     */
    protected void waitFor(long millis) {
        Object lock = new Object();
        synchronized (lock) {
            try {
                lock.wait(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // good practice if don't throw
                getLog().warn("Spuriously interrupted while waiting for " + millis + "ms", e);
            }
        }
    }
}
