/*
 * Context.java
 * Copyright (C) 2005, 2013, 2025 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.servlet;

import org.bluezoo.gumdrop.ContainerClassLoader;
import org.bluezoo.gumdrop.DependencyClassLoader;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.TimerHandle;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.servlet.jndi.AdministeredObject;
import org.bluezoo.gumdrop.servlet.jndi.ConnectionFactory;
import org.bluezoo.gumdrop.servlet.jndi.DataSourceDef;
import org.bluezoo.gumdrop.servlet.jndi.EjbRef;
import org.bluezoo.gumdrop.servlet.jndi.Injectable;
import org.bluezoo.gumdrop.servlet.jndi.InjectionTarget;
import org.bluezoo.gumdrop.servlet.jndi.JmsConnectionFactory;
import org.bluezoo.gumdrop.servlet.jndi.JmsDestination;
import org.bluezoo.gumdrop.servlet.jndi.JndiContext;
import org.bluezoo.gumdrop.servlet.jndi.MailSession;
import org.bluezoo.gumdrop.servlet.jndi.PersistenceContextRef;
import org.bluezoo.gumdrop.servlet.jndi.PersistenceUnitRef;
import org.bluezoo.gumdrop.servlet.jndi.Resource;
import org.bluezoo.gumdrop.servlet.jndi.ResourceRef;
import org.bluezoo.gumdrop.servlet.jndi.ServiceRef;
import org.bluezoo.gumdrop.servlet.jndi.ServletInitialContext;
import org.bluezoo.gumdrop.servlet.manager.ManagerContainerServer;
import org.bluezoo.gumdrop.servlet.manager.ManagerContextServer;
import org.bluezoo.gumdrop.servlet.manager.HitStatistics;
import org.bluezoo.gumdrop.servlet.session.SessionContext;
import org.bluezoo.gumdrop.servlet.session.SessionManager;
import org.bluezoo.gumdrop.util.IteratorEnumeration;
import org.bluezoo.gumdrop.util.JulWarnings;
import org.bluezoo.util.ByteArrays;

import org.xml.sax.SAXException;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.MessageFormat;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resources;
import javax.annotation.security.DeclareRoles;
import javax.annotation.security.RunAs;
import javax.ejb.EJB;
import javax.ejb.EJBs;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.persistence.PersistenceContext;
import javax.persistence.PersistenceContexts;
import javax.persistence.PersistenceUnit;
import javax.persistence.PersistenceUnits;
import jakarta.servlet.*;
import jakarta.servlet.annotation.HandlesTypes;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.annotation.WebListener;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.descriptor.JspConfigDescriptor;
import org.bluezoo.gumdrop.servlet.jsp.InMemoryJavaCompiler;
import org.bluezoo.gumdrop.servlet.jsp.JspCodeGenerator;
import org.bluezoo.gumdrop.servlet.jsp.JspDependencyTracker;
import org.bluezoo.gumdrop.servlet.jsp.JspPage;
import org.bluezoo.gumdrop.servlet.jsp.JspParseException;
import org.bluezoo.gumdrop.servlet.jsp.JspParserFactory;
import org.bluezoo.gumdrop.servlet.jsp.JspPropertyGroupResolver;
import org.bluezoo.gumdrop.servlet.jsp.JspServlet;
import org.bluezoo.gumdrop.servlet.jsp.TaglibRegistry;
import org.bluezoo.gumdrop.telemetry.TelemetryConfig;
import org.bluezoo.gumdrop.telemetry.EventLogger;
import java.net.URLClassLoader;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionActivationListener;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionBindingListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;
import jakarta.servlet.http.MappingMatch;
import javax.xml.ws.WebServiceRef;
import javax.xml.ws.WebServiceRefs;

/**
 * The application context represents the single point of contact for all
 * servlets and associated data in the application.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class Context extends DeploymentDescriptor implements ManagerContextServer, SessionContext, Comparator<WebFragment> {

    static final ResourceBundle L10N = ResourceBundle.getBundle("org.bluezoo.gumdrop.servlet.L10N");

    public static final Logger LOGGER = Logger.getLogger("org.bluezoo.gumdrop.servlet");

    private EventLogger events() {
        return getTelemetryConfig().getLogger(Context.class, L10N);
    }

    private static final String SCI_SERVICE =
            "META-INF/services/jakarta.servlet.ServletContainerInitializer";

    Container container;
    String contextPath;
    Path root;
    private ContainerClassLoader containerClassLoader;
    private ContextClassLoader contextClassLoader;
    byte[] digest; // SHA-256 digest of web.xml

    // -- Resource lookup caches (issue #137) --
    //
    // getResource/getResourcePaths used to reopen the WAR (Archive.open(root))
    // and, on a miss, fully enumerate every entry just to find WEB-INF/lib/
    // *.jar files - on every static-file request, since DefaultServlet calls
    // getResource up to three times per request. warArchive is opened once
    // and kept open for the life of the context; warIndex is built from a
    // single enumeration pass on first use and cached thereafter, serving
    // subsequent directory-listing lookups from a map instead of rescanning.
    // Lib jar archive handles are cached the same way rather than reopened
    // per lookup.
    private Archive warArchive;
    private volatile WarIndex warIndex;
    private final Map<String, Archive> libArchiveCache = new ConcurrentHashMap<>();

    /**
     * Cached index over a WAR-packaged context's entries: which entries are
     * the immediate children of a given directory path, and which are
     * WEB-INF/lib/*.jar files. Built once, from one enumeration pass.
     */
    private static final class WarIndex {
        final Map<String, Set<String>> childrenByDir;
        final List<String> libJarEntryNames;

        WarIndex(Map<String, Set<String>> childrenByDir, List<String> libJarEntryNames) {
            this.childrenByDir = childrenByDir;
            this.libJarEntryNames = libJarEntryNames;
        }
    }

    /**
     * Returns the cached, kept-open {@link Archive} for this WAR-packaged
     * context's root, opening it once on first use.
     */
    synchronized Archive getWarArchive() throws IOException {
        if (warArchive == null) {
            warArchive = Archive.open(root);
        }
        return warArchive;
    }

    /**
     * Returns the cached {@link WarIndex}, building it from a single
     * enumeration pass over the WAR the first time it is needed.
     */
    private WarIndex getWarIndex() throws IOException {
        WarIndex index = warIndex;
        if (index != null) {
            return index;
        }
        synchronized (this) {
            index = warIndex;
            if (index != null) {
                return index;
            }
            Map<String, Set<String>> childrenByDir = new HashMap<>();
            List<String> libJarEntryNames = new ArrayList<>();
            String libPath = "WEB-INF/lib/";
            Archive warFile = getWarArchive();
            for (String entry : warFile.entryNames()) {
                // Reject a malicious/malformed WAR entry (e.g. containing
                // "../") here, at the point the untrusted archive-entry
                // name is first read, rather than downstream where it is
                // later used to build a filesystem path (Zip Slip /
                // CWE-22) - entries this filters out are simply excluded
                // from the index, never resolvable via getResource(Paths).
                if (!isSafeArchiveEntryName(entry)) {
                    continue;
                }
                // Each entry (file or directory marker) is bucketed under its
                // parent directory, and every ancestor directory is
                // registered under its own parent too (archives need not
                // contain explicit directory markers). Directory children
                // keep their trailing '/', as getResourcePaths requires.
                String child = entry;
                while (child.length() > 0) {
                    String trimmed = child.endsWith("/")
                            ? child.substring(0, child.length() - 1)
                            : child;
                    if (trimmed.isEmpty()) {
                        break;
                    }
                    int lastSlash = trimmed.lastIndexOf('/');
                    String parentDir = (lastSlash == -1) ? "" : trimmed.substring(0, lastSlash + 1);
                    Set<String> children = childrenByDir.get(parentDir);
                    if (children == null) {
                        children = new LinkedHashSet<>();
                        childrenByDir.put(parentDir, children);
                    }
                    children.add(child);
                    if (parentDir.isEmpty()) {
                        break;
                    }
                    child = parentDir;
                }
                if (entry.startsWith(libPath) && entry.toLowerCase().endsWith(".jar")
                        && entry.indexOf('/', libPath.length()) == -1) {
                    libJarEntryNames.add(entry);
                }
            }
            index = new WarIndex(childrenByDir, libJarEntryNames);
            warIndex = index;
            return index;
        }
    }

    /**
     * Returns whether a raw archive entry name is safe to use in building
     * an index/filesystem path: no absolute path, no {@code ..} segment,
     * no embedded NUL. Guards against a crafted WAR/lib-jar entry escaping
     * the context root (Zip Slip, CWE-22) via {@code contextClassLoader
     * .getFile(...)} or similar downstream filesystem operations.
     */
    private static boolean isSafeArchiveEntryName(String entry) {
        if (entry.isEmpty() || entry.charAt(0) == '/' || entry.indexOf('\0') >= 0) {
            return false;
        }
        for (String part : entry.split("/", -1)) {
            if ("..".equals(part)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns a cached, kept-open {@link Archive} for a lib jar, opening it
     * once rather than reopening it per lookup. For an exploded context the
     * jar is read in place; for a WAR it is read out of the WAR (extracted
     * to a temporary file where the WAR is on the default file system).
     *
     * @param path the resource path of the jar, with or without leading '/'
     */
    Archive getLibArchive(String path) throws IOException {
        if (path.charAt(0) != '/') {
            path = "/" + path;
        }
        Archive archive = libArchiveCache.get(path);
        if (archive != null) {
            return archive;
        }
        synchronized (libArchiveCache) {
            archive = libArchiveCache.get(path);
            if (archive != null) {
                return archive;
            }
            String entry = path.substring(1);
            if (Files.isDirectory(root)) {
                Path jarPath = root.resolve(entry);
                archive = Archive.open(jarPath);
            } else {
                String suffix = (contextPath + path).replace('/', '_');
                Archive war = getWarArchive();
                archive = war.nested(entry, suffix);
                if (archive == null) {
                    throw new FileNotFoundException(path);
                }
            }
            libArchiveCache.put(path, archive);
            return archive;
        }
    }

    /**
     * Closes cached WAR/lib-jar handles opened for resource lookups.
     * Called from {@link #destroy()}.
     */
    private void closeResourceCaches() {
        synchronized (this) {
            if (warArchive != null) {
                try {
                    warArchive.close();
                } catch (IOException e) {
                    events().warn("warn.error_closing_war").thrown(e).emit();
                }
                warArchive = null;
            }
            warIndex = null;
        }
        for (Archive jar : libArchiveCache.values()) {
            try {
                jar.close();
            } catch (IOException e) {
                events().warn("warn.error_closing_lib_jar").thrown(e).emit();
            }
        }
        libArchiveCache.clear();
    }

    private static final String TEMPDIR_ATTRIBUTE = "jakarta.servlet.context.tempdir";

    // The SRV.3.7.1 temporary directory is created on first use rather than
    // for every context at construction, so a context that never exposes it
    // (the common case) does no file system work for it.
    private boolean tempDirPending;

    Map<String,Realm> realms = new LinkedHashMap<>();

    // ConcurrentHashMap rather than a synchronized LinkedHashMap: both are
    // read on the hot per-request path (getInitParameter, getAttribute -
    // the latter especially common in application code) and a shared
    // monitor there is pure contention for no benefit, since neither
    // needs cross-key/ordering atomicity with its own reads (issue #140).
    Map<String,String> initParams = new ConcurrentHashMap<>();
    Map<String,Object> attributes = new ConcurrentHashMap<>();
    Map<String,Filter> filters = new LinkedHashMap<>();
    Map<String,Servlet> servlets = new LinkedHashMap<>();

    Collection<ServletContextListener> servletContextListeners = new ConcurrentLinkedDeque<>();
    Collection<ServletContextAttributeListener> servletContextAttributeListeners = new ConcurrentLinkedDeque<>();
    Collection<HttpSessionListener> sessionListeners = new ConcurrentLinkedDeque<>();
    Collection<HttpSessionIdListener> sessionIdListeners = new ConcurrentLinkedDeque<>();
    Collection<HttpSessionAttributeListener> sessionAttributeListeners = new ConcurrentLinkedDeque<>();
    Collection<HttpSessionActivationListener> sessionActivationListeners = new ConcurrentLinkedDeque<>();
    Collection<HttpSessionBindingListener> sessionBindingListeners = new ConcurrentLinkedDeque<>();
    Collection<ServletRequestListener> servletRequestListeners = new ConcurrentLinkedDeque<>();
    Collection<ServletRequestAttributeListener> servletRequestAttributeListeners = new ConcurrentLinkedDeque<>();

    SessionManager sessionManager;
    /** Session timeout in minutes where the application gives none. */
    private static final int DEFAULT_SESSION_TIMEOUT = 30;

    int sessionTimeout = DEFAULT_SESSION_TIMEOUT;
    long sessionsLastInvalidated;
    /** Interval between timer-driven session expiry sweeps (issue #311). */
    private static final long SESSION_SWEEP_INTERVAL_MS = 1000;
    TimerHandle sessionSweepTimer;
    private Gumdrop gumdrop;

    /**
     * Returns the telemetry configuration this context's events go to: its
     * runtime's, else its container's, else one of its own, which prints
     * events through {@code java.util.logging}. Never null.
     */
    synchronized TelemetryConfig getTelemetryConfig() {
        Gumdrop g = gumdrop;
        if (g != null) {
            return g.getTelemetryConfig();
        }
        Container c = container;
        if (c != null) {
            return c.getTelemetryConfig();
        }
        if (standaloneTelemetry == null) {
            standaloneTelemetry = new TelemetryConfig();
        }
        return standaloneTelemetry;
    }
    private TelemetryConfig standaloneTelemetry;

    String secureHost;
    boolean distributable;
    int maxParameterCount = 10000;
    int maxPartCount = 1000;
    boolean initialized;

    /**
     * Application classes discovered during {@link #scan}, used to satisfy
     * {@code @HandlesTypes} for {@link ServletContainerInitializer} processing.
     */
    final Set<Class<?>> scannedApplicationClasses = new LinkedHashSet<>();

    // TODO: EAR deployment support -- moduleName and defaultContextPath should
    // be populated from application.xml when deployed inside an EAR
    String moduleName;
    String defaultContextPath;
    String requestCharacterEncoding;
    String responseCharacterEncoding;
    List<String> absoluteOrdering = new ArrayList<>();

    Map<String,? extends ServletRegistration> servletRegistrations = new LinkedHashMap<>();

    // JSP parser factory
    private JspParserFactory jspParserFactory;
    
    // In-memory JSP compiler (eliminates temp file I/O)
    private InMemoryJavaCompiler jspCompiler;
    
    // JSP dependency tracker for incremental compilation
    private JspDependencyTracker jspDependencyTracker;
    
    Map<String,? extends FilterRegistration> filterRegistrations = new LinkedHashMap<>();

    ServletDef defaultServletDef;

    /**
     * Index over {@link #servletMappings} and {@link #filterMappings}
     * (issue #302), replacing the O(mappings x patterns) linear scan
     * {@link #matchServletMapping} and the filter-mapping block in {@link
     * #getRequestDispatcher} used to run, under {@code synchronized(this)},
     * on every single request.
     *
     * <p>Built lazily on first use rather than at a single fixed point in
     * the deploy lifecycle: {@code servletMappings}/{@code filterMappings}
     * can still be appended to after the deployment descriptor is parsed
     * and resolved -- by web-fragment merging ({@link #scan}) and by
     * dynamic registration from a {@code ServletContextListener}'s {@code
     * contextInitialized} (Servlet spec: {@code ServletContext.addServlet}/
     * {@code addFilter} and their {@code addMapping}/{@code
     * addMappingForUrlPatterns}, both only legal during that callback).
     * Since no request is dispatched until {@link #init} has fully
     * returned -- after every such registration point has already run --
     * building on first use, rather than at any one point inside {@code
     * load()}/{@code init()}, is guaranteed to see the final, complete set
     * of mappings without needing to hook every mutation site individually.
     *
     * <p>Each field holds a fully-built, effectively-immutable snapshot,
     * published via this single {@code volatile} reference: readers take
     * one volatile read and then need no further synchronization, and
     * {@link #reset()} (called by {@link #reload()} before mappings are
     * re-populated) invalidates by writing {@code null}, mirroring {@link
     * org.bluezoo.gumdrop.servlet.Container#contextsByPath}'s existing
     * approach to the equivalent problem one level up (issue #194) --
     * adapted to an atomically-swapped snapshot here because, unlike a
     * {@code ConcurrentSkipListMap}, this index has more than one field
     * that must all be replaced together.
     */
    private volatile ServletMappingIndex servletMappingIndex;
    private volatile FilterMappingIndex filterMappingIndex;
    private volatile SecurityConstraintIndex securityConstraintIndex;


    HitStatisticsImpl hitStatistics = new HitStatisticsImpl();

    /** SHA-256 of the official manager.war, generated at build time. */
    private final byte[] managerDigest = loadManagerWarDigest();

    private static byte[] loadManagerWarDigest() {
        try (InputStream in = Context.class.getResourceAsStream("/META-INF/gumdrop-manager-war.sha256")) {
            if (in == null) {
                return new byte[0];
            }
            StringBuilder hex = new StringBuilder();
            byte[] buf = new byte[256];
            for (int len = in.read(buf); len != -1; len = in.read(buf)) {
                hex.append(new String(buf, 0, len, StandardCharsets.US_ASCII));
            }
            String trimmed = hex.toString().trim();
            if (trimmed.isEmpty()) {
                return new byte[0];
            }
            return ByteArrays.toByteArray(trimmed);
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /**
     * Initializes internal state after container, path, and root are set.
     * Called by the constructor.
     */
    private void initializeInternal() {
        if (container == null || contextPath == null || root == null) {
            throw new IllegalStateException("Container, path, and root must be set before initialization");
        }

        // Create session manager
        this.sessionManager = new SessionManager(this);

        // Work out if this context is the manager webapp
        boolean manager = false;
        Path rootName = root.getFileName();
        if (Files.isRegularFile(root) && rootName != null
                && rootName.toString().equals("manager.war")) {
            // compute checksum of the file and compare to correct version
            try (InputStream in = Files.newInputStream(root)) {
                MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                DigestInputStream sha256in = new DigestInputStream(in, sha256);
                byte[] buf = new byte[Math.max(4096, in.available())];
                for (int len = sha256in.read(buf); len != -1; len = sha256in.read(buf)) {
                }
                byte[] computedDigest = sha256.digest();
                if (managerDigest.length > 0 && ByteArrays.equals(computedDigest, managerDigest)) {
                    manager = true;
                }
            } catch (NoSuchAlgorithmException e) {
                // fatal
                RuntimeException e2 = new RuntimeException("No SHA-256 support in JRE");
                e2.initCause(e);
                throw e2;
            } catch (IOException e) {
                events().error("err.manager_war_checksum").attr("root", String.valueOf(root)).thrown(e).emit();
            }
        }

        sessionsLastInvalidated = System.currentTimeMillis();

        ClassLoader classLoader = Context.class.getClassLoader();
        if (classLoader instanceof ContainerClassLoader) {
            containerClassLoader = (ContainerClassLoader) classLoader;
            contextClassLoader = new ContextClassLoader(containerClassLoader, this, manager);
        } else {
            // Fallback for test environments without the full classloader hierarchy
            containerClassLoader = null;
            contextClassLoader = new ContextClassLoader(classLoader, this, manager);
        }

        reset();
    }

    public Context(Container container, String contextPath, File root) {
        this(container, contextPath, (root == null) ? null : root.toPath());
    }

    /**
     * Creates a context whose root is a path on any file system (a
     * package-private seam so that tests can use an in-memory file system).
     */
    Context(Container container, String contextPath, Path root) {
        if (contextPath.endsWith("/")) {
            throw new IllegalArgumentException("Illegal context path: " + contextPath);
        }
        this.container = container;
        this.contextPath = contextPath;
        this.root = root;
        initializeInternal();
    }

    @Override public ManagerContainerServer getContainer() {
        return container;
    }

    @Override public ThreadPoolExecutor getWorkerThreadPool() {
        return container.getWorkerThreadPool();
    }

    @Override public Duration getWorkerKeepAlive() {
        return container.getWorkerKeepAlive();
    }

    @Override public void setWorkerKeepAlive(Duration val) {
        container.workerKeepAlive(val);
    }

    @Override public HitStatistics getHitStatistics() {
        return hitStatistics;
    }

    @Override public String getRoot() {
        return root.toString();
    }

    /**
     * Sets the host (and optional port) that requests to a resource with a
     * confidential transport guarantee are redirected to over HTTPS. Without
     * it such a request over plain HTTP is answered with a 500 error.
     *
     * @param value the secure host, for example {@code example.com:8443}
     * @return this context
     */
    public Context secureHost(String value) {
        secureHost = value;
        return this;
    }

    /**
     * Sets the most parameters, from the query string and a form body
     * together, that one request may have. A request with more fails with
     * {@link IllegalStateException} when its parameters are read.
     *
     * @param value the limit, or 0 for none; the default is 10000
     * @return this context
     */
    public Context maxParameterCount(int value) {
        maxParameterCount = value;
        return this;
    }

    /**
     * Sets the most parts one multipart request may have. A request with
     * more fails with {@link IllegalStateException} from {@code getParts}.
     *
     * @param value the limit, or 0 for none; the default is 1000
     * @return this context
     */
    public Context maxPartCount(int value) {
        maxPartCount = value;
        return this;
    }

    public Context distributable(boolean flag) {
        if (initialized) {
            throw new IllegalStateException();
        }
        distributable = flag;
        return this;
    }

    void reset() {
        super.reset();

        servletMappingIndex = null;
        filterMappingIndex = null;
        securityConstraintIndex = null;

        initParams.clear();
        attributes.clear();
        filters.clear();
        servlets.clear();
        distributable = false;
        initialized = false;
        sessionTimeout = DEFAULT_SESSION_TIMEOUT;

        servletContextListeners.clear();
        servletContextAttributeListeners.clear();
        sessionListeners.clear();
        sessionIdListeners.clear();
        sessionAttributeListeners.clear();
        sessionActivationListeners.clear();
        sessionBindingListeners.clear();
        servletRequestListeners.clear();
        servletRequestAttributeListeners.clear();

        scannedApplicationClasses.clear();

        contextClassLoader.reset();

        // Temporary working directory (SRV.3.7.1): created on first use
        tempDirPending = true;

        hitStatistics = new HitStatisticsImpl();
    }
    
    /**
     * Loads this context from the deployment descriptor.
     */
    public void load() throws IOException, SAXException {
        // Until this returns normally the context is only partly set up,
        // and stays that way if it does not
        loadFailed = true;
        loadDescriptors();
        loadFailed = false;
    }

    /**
     * Whether the last {@link #load()} did not complete. Such a context
     * is not initialised, and requests for it are answered as unavailable.
     */
    volatile boolean loadFailed;

    private void loadDescriptors() throws IOException, SAXException {
        // Initialize internal state if not already done (for no-arg constructor path)
        if (sessionManager == null) {
            initializeInternal();
        }
        InputStream webXml = getResourceAsStream("/WEB-INF/web.xml");
        DeploymentDescriptorParser parser = new DeploymentDescriptorParser(getTelemetryConfig());
        if (webXml != null) {
            parser.parse(this, webXml);
            resolve();
        }
        if (!metadataComplete) {
            scan(parser);
        }
        // before the initializers, which may set a timeout of their own
        if (sessionConfig != null && sessionConfig.sessionTimeout != SessionConfig.UNSET) {
            sessionTimeout = sessionConfig.sessionTimeout;
        }
        processServletContainerInitializers();
        // digest
        this.digest = parser.getDigest();
        // Set context on filterdefs, servletdefs, listenerdefs
        for (FilterDef fd : filterDefs.values()) {
            fd.context = this;
        }
        for (ServletDef sd : servletDefs.values()) {
            sd.context = this;
        }
        for (ListenerDef ld : listenerDefs) {
            ld.context = this;
        }

        // Default servlet
        defaultServletDef = null;
        for (ServletMapping sm : servletMappings) {
            if (sm.urlPatterns.contains("/")) {
                defaultServletDef = sm.servletDef;
                break;
            }
        }
        if (defaultServletDef == null) {
            defaultServletDef = new ServletDef();
            defaultServletDef.context = this;
            defaultServletDef.displayName = L10N.getString("default_servlet_display_name");
            defaultServletDef.name = null;
            defaultServletDef.className = DefaultServlet.class.getName();
            defaultServletDef.loadOnStartup = 0;
            servletDefs.put(null, defaultServletDef);
            ServletMapping defaultServletMapping = new ServletMapping();
            defaultServletMapping.servletDef = defaultServletDef;
            defaultServletMapping.servletName = null;
            defaultServletMapping.addUrlPattern("/");
            servletMappings.add(defaultServletMapping);
        }

        // JSP servlet - configure automatically if not already mapped
        boolean jspMapped = false;
        for (ServletMapping sm : servletMappings) {
            if (sm.urlPatterns.contains("*.jsp") || sm.urlPatterns.contains("*.jspx")) {
                jspMapped = true;
                break;
            }
        }
        if (!jspMapped) {
            ServletDef jspServletDef = new ServletDef();
            jspServletDef.context = this;
            jspServletDef.displayName = L10N.getString("jsp_servlet_display_name");
            jspServletDef.name = "jsp";
            jspServletDef.className = JspServlet.class.getName();
            jspServletDef.loadOnStartup = 3;
            servletDefs.put("jsp", jspServletDef);
            
            ServletMapping jspServletMapping = new ServletMapping();
            jspServletMapping.servletDef = jspServletDef;
            jspServletMapping.servletName = "jsp";
            jspServletMapping.addUrlPattern("*.jsp");
            jspServletMapping.addUrlPattern("*.jspx");
            servletMappings.add(jspServletMapping);
            
            events().info("info.jsp_servlet_auto_configured").emit();
        }

    }

    /**
     * Scan the web application and add any web fragments or annotations.
     */
    void scan(DeploymentDescriptorParser parser) throws IOException, SAXException {
        // Process WEB-INF/classes (recursively; classes may live in packages)
        scanClassesDirectory(parser, this, "/WEB-INF/classes/");
        // Process WEB-INF/lib
        List<WebFragment> webFragments = new ArrayList<>();
        Set<String> resourcePaths = getResourcePaths("/WEB-INF/lib/", false);
        if (resourcePaths != null) {
            for (String resourcePath : resourcePaths) {
                if (resourcePath.toLowerCase().endsWith(".jar")) {
                    scanJar(parser, resourcePath, webFragments);
                }
            }
        }
        // Order web fragments
        Collections.sort(webFragments, this);
        // Merge them into context
        for (WebFragment webFragment : webFragments) {
            merge(webFragment);
        }
    }

    private static final String WEB_INF_CLASSES_PREFIX = "/WEB-INF/classes/";

    /**
     * Returns whether an entry of a jar, or a path under WEB-INF/classes,
     * is a class to scan. A module descriptor is not a class, and the
     * entries under META-INF (the versioned classes of a multi-release
     * jar) are not classes under the names they would be given.
     *
     * @param entry the entry name, relative to the root of the class path
     */
    static boolean isScannableClassEntry(String entry) {
        if (!entry.endsWith(".class")) {
            return false;
        }
        if (entry.startsWith("META-INF/")) {
            return false;
        }
        return !entry.equals("module-info.class") && !entry.endsWith("/module-info.class");
    }

    private void scanClassesDirectory(DeploymentDescriptorParser parser,
            DeploymentDescriptor descriptor, String basePath)
            throws IOException, SAXException {
        Set<String> resourcePaths = getResourcePaths(basePath, false);
        if (resourcePaths == null) {
            return;
        }
        for (String resourcePath : resourcePaths) {
            String entry = resourcePath.startsWith(WEB_INF_CLASSES_PREFIX)
                    ? resourcePath.substring(WEB_INF_CLASSES_PREFIX.length())
                    : resourcePath;
            if (isScannableClassEntry(entry)) {
                String className = entry.substring(0, entry.length() - 6).replace('/', '.');
                InputStream in = getResourceAsStream(resourcePath);
                scanClass(descriptor, className, in);
            } else if (isResourceDirectory(resourcePath)) {
                String nested = resourcePath.endsWith("/")
                        ? resourcePath
                        : resourcePath + "/";
                scanClassesDirectory(parser, descriptor, nested);
            }
        }
    }

    private boolean isResourceDirectory(String resourcePath) {
        if (Files.isDirectory(root)) {
            String entry = resourcePath.charAt(0) == '/'
                    ? resourcePath.substring(1)
                    : resourcePath;
            Path file = root.resolve(entry);
            return Files.isDirectory(file);
        }
        String entryPath = resourcePath.charAt(0) == '/'
                ? resourcePath.substring(1)
                : resourcePath;
        if (!entryPath.endsWith("/")) {
            entryPath = entryPath + "/";
        }
        try {
            WarIndex index = getWarIndex();
            Set<String> children = index.childrenByDir.get(entryPath);
            return children != null && !children.isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Discovers and invokes {@link ServletContainerInitializer} implementations
     * (Servlet spec section 8.3.2). Runs after descriptor merge and annotation
     * scanning, before listener and servlet initialisation in {@link #init()}.
     */
    void processServletContainerInitializers() {
        for (ServletContainerInitializer sci : discoverServletContainerInitializers()) {
            Set<Class<?>> types = new LinkedHashSet<>();
            if (!metadataComplete) {
                HandlesTypes handlesTypes =
                        sci.getClass().getAnnotation(HandlesTypes.class);
                if (handlesTypes != null) {
                    for (Class<?> handleType : handlesTypes.value()) {
                        for (Class<?> scanned : scannedApplicationClasses) {
                            if (isHandled(handleType, scanned)) {
                                types.add(scanned);
                            }
                        }
                    }
                }
            }
            try {
                sci.onStartup(types, this);
            } catch (ServletException e) {
                events().error("err.sci_startup")
                        .attr("provider", sci.getClass().getName())
                        .thrown(e).emit();
            }
        }
    }

    /**
     * Returns whether a scanned class is one an initializer asked for by
     * naming {@code handleType} in {@code @HandlesTypes} (Servlet spec
     * section 8.2.4): a class that extends or implements the type or, for
     * an annotation type, one annotated with it on the class or on any of
     * its fields or methods. The type itself is not such a class. Only an
     * annotation retained at run time can be seen.
     */
    static boolean isHandled(Class<?> handleType, Class<?> scanned) {
        if (handleType == scanned) {
            return false;
        }
        if (handleType.isAssignableFrom(scanned)) {
            return true;
        }
        if (!handleType.isAnnotation()) {
            return false;
        }
        Class<? extends Annotation> annotationType = handleType.asSubclass(Annotation.class);
        try {
            if (scanned.isAnnotationPresent(annotationType)) {
                return true;
            }
            for (Field field : scanned.getDeclaredFields()) {
                if (field.isAnnotationPresent(annotationType)) {
                    return true;
                }
            }
            for (Method method : scanned.getDeclaredMethods()) {
                if (method.isAnnotationPresent(annotationType)) {
                    return true;
                }
            }
        } catch (LinkageError e) {
            // A field or method of the class names a type that is not
            // there, typically an optional dependency of a library. The
            // class cannot be used either, so it is not handed over.
        }
        return false;
    }

    private List<ServletContainerInitializer> discoverServletContainerInitializers() {
        Set<String> providerNames = new LinkedHashSet<>();
        try {
            collectServiceProviders("/WEB-INF/classes/" + SCI_SERVICE, providerNames);
            Set<String> libs = getResourcePaths("/WEB-INF/lib/", false);
            if (libs != null) {
                List<String> sorted = new ArrayList<>(libs);
                Collections.sort(sorted);
                for (String libPath : sorted) {
                    if (!libPath.toLowerCase().endsWith(".jar")) {
                        continue;
                    }
                    Archive jarFile = getLibArchive(libPath);
                    InputStream service = jarFile.stream(SCI_SERVICE);
                    if (service != null) {
                        readServiceProviders(service, providerNames);
                    }
                }
            }
            // Initializers the container provides (Servlet spec section
            // 8.2.4): declared by the jars on its own class path, such as
            // a framework installed in its lib directory, which the
            // application's class loader sees through its parent.
            ClassLoader parent = contextClassLoader.getParent();
            if (parent != null) {
                Enumeration<URL> services = parent.getResources(SCI_SERVICE);
                while (services.hasMoreElements()) {
                    URL service = services.nextElement();
                    readServiceProviders(service.openStream(), providerNames);
                }
            }
        } catch (IOException e) {
            events().error("err.load_resource").attr("resource", SCI_SERVICE).thrown(e).emit();
        }
        List<ServletContainerInitializer> initializers = new ArrayList<>();
        for (String providerName : providerNames) {
            try {
                Class<?> t = contextClassLoader.loadClass(providerName);
                if (!ServletContainerInitializer.class.isAssignableFrom(t)) {
                    events().error("err.sci_startup").attr("provider", providerName).emit();
                    continue;
                }
                initializers.add((ServletContainerInitializer)
                        t.getDeclaredConstructor().newInstance());
            } catch (ReflectiveOperationException e) {
                events().error("err.sci_startup").attr("provider", providerName).thrown(e).emit();
            }
        }
        return initializers;
    }

    private void collectServiceProviders(String resourcePath, Set<String> providers)
            throws IOException {
        readServiceProviders(getResourceAsStream(resourcePath), providers);
    }

    private static void readServiceProviders(InputStream in, Set<String> providers)
            throws IOException {
        if (in == null) {
            return;
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int ci = line.indexOf('#');
                if (ci >= 0) {
                    line = line.substring(0, ci);
                }
                line = line.trim();
                if (!line.isEmpty()) {
                    providers.add(line);
                }
            }
        }
    }

    public int compare(WebFragment frag1, WebFragment frag2) {
        String name1 = frag1.name;
        String name2 = frag2.name;
        // 8.2.2 case 1
        int name1Index = absoluteOrdering.indexOf(frag1.name);
        int name2Index = absoluteOrdering.indexOf(frag2.name);
        int othersIndex = absoluteOrdering.indexOf(WebFragment.OTHERS);
        if (name1Index == -1) {
            name1Index = (othersIndex != -1) ? othersIndex : Integer.MAX_VALUE;
        }
        if (name2Index == -1) {
            name2Index = (othersIndex != -1) ? othersIndex : Integer.MAX_VALUE;
        }
        if (name1Index != name2Index) {
            return name1Index - name2Index;
        }
        // 8.2.2 case 2
        if (frag1.isBefore(frag2) && !frag2.isBefore(frag1)) {
            return -1;
        }
        if (frag2.isBefore(frag1) && !frag1.isBefore(frag2)) {
            return 1;
        }
        if (frag1.isAfter(frag2) && !frag2.isAfter(frag1)) {
            return 1;
        }
        if (frag2.isAfter(frag1) && !frag1.isAfter(frag2)) {
            return -1;
        }
        if (frag1.isBeforeOthers() && !frag2.isBeforeOthers()) {
            return -1;
        }
        if (frag2.isBeforeOthers() && !frag1.isBeforeOthers()) {
            return 1;
        }
        if (frag1.isAfterOthers() && !frag2.isAfterOthers()) {
            return 1;
        }
        if (frag2.isAfterOthers() && !frag1.isAfterOthers()) {
            return -1;
        }
        return 0;
    }

    void scanJar(DeploymentDescriptorParser parser, String path, List<WebFragment> webFragments) throws IOException, SAXException {
        String webFragmentPath = "/META-INF/web-fragment.xml";
        try {
            Archive jarFile = getLibArchive(path);
            WebFragment webFragment = new WebFragment();
            // load web fragment
            InputStream in = jarFile.stream(webFragmentPath.substring(1));
            if (in != null) {
                parser.parse(webFragment, in);
                webFragment.resolve();
            }
            // 8.2.2 rule 1d
            boolean noOthers = !absoluteOrdering.isEmpty() && absoluteOrdering.contains(WebFragment.OTHERS);
            boolean exclude = (noOthers && !absoluteOrdering.contains(webFragment.name));
            if (!exclude && !webFragment.metadataComplete) {
                // scan classes in jar for annotations
                for (String entry : jarFile.entryNames()) {
                    if (isScannableClassEntry(entry)) {
                        String className = entry.substring(0, entry.length() - 6).replace('/', '.');
                        InputStream classIn = jarFile.stream(entry);
                        scanClass(webFragment, className, classIn);
                    }
                }
            }
            if (!exclude && !webFragment.isEmpty()) {
                webFragments.add(webFragment);
            }
        } catch (IOException e) {
            events().error("err.load_resource").attr("resource", path).thrown(e).emit();
        }
    }
    
    // The annotation, EJB, persistence and web service APIs are optional
    // at run time. Naming a class that is absent fails when the code that
    // names it first runs, so scanClass tests for an annotation type only
    // where its API is present: a class cannot carry an annotation of an
    // absent type in any case.
    private static final boolean JAKARTA_ANNOTATION = isPresent("jakarta.annotation.Resource");
    private static final boolean JAKARTA_PERSISTENCE = isPresent("jakarta.persistence.PersistenceContext");
    private static final boolean JAVAX_ANNOTATION = isPresent("javax.annotation.Resource");
    private static final boolean JAVAX_EJB = isPresent("javax.ejb.EJB");
    private static final boolean JAVAX_PERSISTENCE = isPresent("javax.persistence.PersistenceContext");
    private static final boolean JAVAX_XML_WS = isPresent("javax.xml.ws.WebServiceRef");

    private static boolean isPresent(String className) {
        try {
            ClassLoader loader = Context.class.getClassLoader();
            Class.forName(className, false, loader);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /**
     * Scan a class for @WebServlet, @WebFilter annotations.
     * The class will be loaded by the context classloader.
     */
    void scanClass(DeploymentDescriptor descriptor, String className, InputStream in) throws IOException, SAXException {
        contextClassLoader.assign(className, in);
        try {
            Class<?> t = contextClassLoader.loadClass(className);
            scannedApplicationClasses.add(t);
            Object target = null;
            for (Annotation annotation : t.getAnnotations()) {
                if (annotation instanceof WebFilter) {
                    WebFilter webFilter = (WebFilter) annotation;
                    if (!Filter.class.isAssignableFrom(t)) {
                        events().error("err.bad_annotation").attr("class_name", className).emit();
                        return;
                    }
                    FilterDef filterDef;
                    if (target == null) {
                        filterDef = new FilterDef();
                        target = filterDef;
                    } else {
                        filterDef = (FilterDef) target;
                    }
                    filterDef.init(webFilter, className);
                    descriptor.addFilterDef(filterDef);
                    // value is the same attribute as urlPatterns under
                    // another name; only one of them may be given
                    String[] urlPatterns = webFilter.urlPatterns();
                    if (urlPatterns.length == 0) {
                        urlPatterns = webFilter.value();
                    }
                    if (urlPatterns.length > 0) {
                        FilterMapping filterMapping = new FilterMapping(webFilter.dispatcherTypes());
                        filterMapping.filterDef = filterDef;
                        filterMapping.filterName = filterDef.name;
                        for (String urlPattern : urlPatterns) {
                            filterMapping.addUrlPattern(urlPattern);
                        }
                        descriptor.addFilterMapping(filterMapping);
                    }
                    String[] servletNames = webFilter.servletNames();
                    if (servletNames.length > 0) {
                        FilterMapping filterMapping = new FilterMapping(webFilter.dispatcherTypes());
                        filterMapping.filterDef = filterDef;
                        filterMapping.filterName = filterDef.name;
                        filterMapping.filterDef = filterDef;
                        for (String servletName : servletNames) {
                            filterMapping.addServletName(servletName);
                        }
                        descriptor.addFilterMapping(filterMapping);
                    }
                } else if (annotation instanceof WebListener) {
                    WebListener webListener = (WebListener) annotation;
                    if (!EventListener.class.isAssignableFrom(t)) {
                        events().error("err.bad_annotation").attr("class_name", className).emit();
                        return;
                    }
                    ListenerDef listenerDef;
                    if (target == null) {
                        listenerDef = new ListenerDef();
                        descriptor.addListenerDef(listenerDef);
                        target = listenerDef;
                    } else {
                        listenerDef = (ListenerDef) target;
                    }
                    listenerDef.init(className);
                    // listener is actually in descriptionGroup so should be
                    // able to have description, icon etc but WebListener
                    // doesn't support that.
                } else if (annotation instanceof WebServlet) {
                    WebServlet webServlet = (WebServlet) annotation;
                    if (!Servlet.class.isAssignableFrom(t)) {
                        events().error("err.bad_annotation").attr("class_name", className).emit();
                        return;
                    }
                    ServletDef servletDef;
                    if (target == null) {
                        servletDef = new ServletDef();
                        target = servletDef;
                    } else {
                        servletDef = (ServletDef) target;
                    }
                    servletDef.init(webServlet, className);
                    descriptor.addServletDef(servletDef);
                    // value is the same attribute as urlPatterns under
                    // another name; only one of them may be given
                    String[] urlPatterns = webServlet.urlPatterns();
                    if (urlPatterns.length == 0) {
                        urlPatterns = webServlet.value();
                    }
                    if (urlPatterns.length > 0) {
                        ServletMapping servletMapping = new ServletMapping();
                        servletMapping.servletDef = servletDef;
                        servletMapping.servletName = servletDef.name;
                        for (String urlPattern : urlPatterns) {
                            servletMapping.addUrlPattern(urlPattern);
                        }
                        descriptor.addServletMapping(servletMapping);
                    }
                } else if (annotation instanceof MultipartConfig) {
                    MultipartConfig multipartConfig = (MultipartConfig) annotation;
                    if (!Servlet.class.isAssignableFrom(t)) {
                        events().error("err.bad_annotation").attr("class_name", className).emit();
                        return;
                    }
                    ServletDef servletDef;
                    if (target == null) {
                        servletDef = new ServletDef();
                        target = servletDef;
                    } else {
                        servletDef = (ServletDef) target;
                    }
                    servletDef.init(multipartConfig);
                } else if (annotation instanceof ServletSecurity) {
                    ServletSecurity servletSecurity = (ServletSecurity) annotation;
                    if (!Servlet.class.isAssignableFrom(t)) {
                        events().error("err.bad_annotation").attr("class_name", className).emit();
                        return;
                    }
                    ServletDef servletDef;
                    if (target == null) {
                        servletDef = new ServletDef();
                        target = servletDef;
                    } else {
                        servletDef = (ServletDef) target;
                    }
                    servletDef.init(servletSecurity);
                } else if (JAVAX_ANNOTATION && annotation instanceof DeclareRoles) {
                    DeclareRoles declareRoles = (DeclareRoles) annotation;
                    for (String roleName : declareRoles.value()) {
                        SecurityRole securityRole = new SecurityRole();
                        securityRole.roleName = roleName;
                        descriptor.addSecurityRole(securityRole);
                    }
                } else if (JAKARTA_ANNOTATION && annotation instanceof jakarta.annotation.security.DeclareRoles) {
                    jakarta.annotation.security.DeclareRoles declareRoles =
                            (jakarta.annotation.security.DeclareRoles) annotation;
                    for (String roleName : declareRoles.value()) {
                        SecurityRole securityRole = new SecurityRole();
                        securityRole.roleName = roleName;
                        descriptor.addSecurityRole(securityRole);
                    }
                } else if (JAVAX_ANNOTATION && annotation instanceof RunAs) {
                    RunAs runAs = (RunAs) annotation;
                    ServletDef servletDef;
                    if (target == null) {
                        servletDef = new ServletDef();
                        target = servletDef;
                    } else {
                        servletDef = (ServletDef) target;
                    }
                    servletDef.init(runAs);
                } else if (JAKARTA_ANNOTATION && annotation instanceof jakarta.annotation.security.RunAs) {
                    jakarta.annotation.security.RunAs runAs =
                            (jakarta.annotation.security.RunAs) annotation;
                    ServletDef servletDef;
                    if (target == null) {
                        servletDef = new ServletDef();
                        target = servletDef;
                    } else {
                        servletDef = (ServletDef) target;
                    }
                    servletDef.init(runAs);
                } else if (JAVAX_EJB && annotation instanceof EJBs) {
                    EJBs ejbs = (EJBs) annotation;
                    for (EJB ejb : ejbs.value()) {
                        initEjbRef(ejb);
                    }
                } else if (JAVAX_PERSISTENCE && annotation instanceof PersistenceContexts) {
                    PersistenceContexts persistenceContexts = (PersistenceContexts) annotation;
                    for (PersistenceContext persistenceContext : persistenceContexts.value()) {
                        initPersistenceContextRef(persistenceContext);
                    }
                } else if (JAKARTA_PERSISTENCE && annotation instanceof jakarta.persistence.PersistenceContexts) {
                    jakarta.persistence.PersistenceContexts persistenceContexts =
                            (jakarta.persistence.PersistenceContexts) annotation;
                    for (jakarta.persistence.PersistenceContext persistenceContext : persistenceContexts.value()) {
                        initPersistenceContextRef(persistenceContext);
                    }
                } else if (JAVAX_PERSISTENCE && annotation instanceof PersistenceUnits) {
                    PersistenceUnits persistenceUnits = (PersistenceUnits) annotation;
                    for (PersistenceUnit persistenceUnit : persistenceUnits.value()) {
                        initPersistenceUnitRef(persistenceUnit);
                    }
                } else if (JAKARTA_PERSISTENCE && annotation instanceof jakarta.persistence.PersistenceUnits) {
                    jakarta.persistence.PersistenceUnits persistenceUnits =
                            (jakarta.persistence.PersistenceUnits) annotation;
                    for (jakarta.persistence.PersistenceUnit persistenceUnit : persistenceUnits.value()) {
                        initPersistenceUnitRef(persistenceUnit);
                    }
                } else if (JAVAX_ANNOTATION && annotation instanceof Resources) {
                    Resources resources = (Resources) annotation;
                    for (javax.annotation.Resource resource : resources.value()) {
                        initResourceRef(resource);
                    }
                } else if (JAKARTA_ANNOTATION && annotation instanceof jakarta.annotation.Resources) {
                    jakarta.annotation.Resources resources =
                            (jakarta.annotation.Resources) annotation;
                    for (jakarta.annotation.Resource resource : resources.value()) {
                        initResourceRef(resource);
                    }
                } else if (JAVAX_XML_WS && annotation instanceof WebServiceRefs) {
                    WebServiceRefs webServiceRefs = (WebServiceRefs) annotation;
                    for (WebServiceRef webServiceRef : webServiceRefs.value()) {
                        initServiceRef(webServiceRef);
                    }
                }
            }
            // field annotations
            for (Field field : t.getDeclaredFields()) { // NB may be private
                for (Annotation annotation : field.getAnnotations()) {
                    if (JAVAX_EJB && annotation instanceof EJB) {
                        EJB ejb = (EJB) annotation;
                        EjbRef ejbRef = initEjbRef(ejb);
                        addInjectionTarget(ejbRef, className, field.getName());
                    } else if (JAVAX_ANNOTATION && annotation instanceof javax.annotation.Resource) {
                        javax.annotation.Resource resource = (javax.annotation.Resource) annotation;
                        ResourceRef resourceRef = initResourceRef(resource);
                        addInjectionTarget(resourceRef, className, field.getName());
                    } else if (JAKARTA_ANNOTATION && annotation instanceof jakarta.annotation.Resource) {
                        jakarta.annotation.Resource resource = (jakarta.annotation.Resource) annotation;
                        ResourceRef resourceRef = initResourceRef(resource);
                        addInjectionTarget(resourceRef, className, field.getName());
                    } else if (JAVAX_PERSISTENCE && annotation instanceof PersistenceContext) {
                        PersistenceContext persistenceContext = (PersistenceContext) annotation;
                        PersistenceContextRef persistenceContextRef = initPersistenceContextRef(persistenceContext);
                        addInjectionTarget(persistenceContextRef, className, field.getName());
                    } else if (JAKARTA_PERSISTENCE && annotation instanceof jakarta.persistence.PersistenceContext) {
                        jakarta.persistence.PersistenceContext persistenceContext =
                                (jakarta.persistence.PersistenceContext) annotation;
                        PersistenceContextRef persistenceContextRef = initPersistenceContextRef(persistenceContext);
                        addInjectionTarget(persistenceContextRef, className, field.getName());
                    } else if (JAVAX_PERSISTENCE && annotation instanceof PersistenceUnit) {
                        PersistenceUnit persistenceUnit = (PersistenceUnit) annotation;
                        PersistenceUnitRef persistenceUnitRef = initPersistenceUnitRef(persistenceUnit);
                        addInjectionTarget(persistenceUnitRef, className, field.getName());
                    } else if (JAKARTA_PERSISTENCE && annotation instanceof jakarta.persistence.PersistenceUnit) {
                        jakarta.persistence.PersistenceUnit persistenceUnit =
                                (jakarta.persistence.PersistenceUnit) annotation;
                        PersistenceUnitRef persistenceUnitRef = initPersistenceUnitRef(persistenceUnit);
                        addInjectionTarget(persistenceUnitRef, className, field.getName());
                    } else if (JAVAX_XML_WS && annotation instanceof WebServiceRef) {
                        WebServiceRef webServiceRef = (WebServiceRef) annotation;
                        ServiceRef serviceRef = initServiceRef(webServiceRef);
                        addInjectionTarget(serviceRef, className, field.getName());
                    }
                }
            }
            // method annotations
            for (Method method : t.getMethods()) {
                for (Annotation annotation : method.getAnnotations()) {
                    if ((JAVAX_ANNOTATION && annotation instanceof PostConstruct)
                            || (JAKARTA_ANNOTATION && annotation instanceof jakarta.annotation.PostConstruct)) {
                        LifecycleCallback callback = new LifecycleCallback();
                        callback.className = className;
                        callback.methodName = method.getName();
                        addPostConstruct(callback);
                    } else if ((JAVAX_ANNOTATION && annotation instanceof PreDestroy)
                            || (JAKARTA_ANNOTATION && annotation instanceof jakarta.annotation.PreDestroy)) {
                        LifecycleCallback callback = new LifecycleCallback();
                        callback.className = className;
                        callback.methodName = method.getName();
                        addPreDestroy(callback);
                    }
                }
            }
        } catch (ClassNotFoundException e) {
            String message = MessageFormat.format(L10N.getString("err.load_resource"), className);
            JulWarnings.severe(LOGGER, message, e);
        } catch (NoClassDefFoundError e) {
            // The class is there but a class it refers to is not. That is
            // routine in a library, whose support for an optional
            // dependency cannot be linked without it, and it is no fault
            // in the application: the class is just not one to scan.
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.log(Level.FINE, MessageFormat.format(L10N.getString("err.load_resource"), className), e);
            }
        }
    }

    void addInjectionTarget(Injectable injectable, String className, String name) {
        InjectionTarget it = new InjectionTarget();
        it.setClassName(className);
        it.setName(name);
        injectable.setInjectionTarget(it);
    }

    EjbRef initEjbRef(EJB config) {
        String name = config.name();
        for (EjbRef ejbRef : ejbRefs) {
            if (name.equals(ejbRef.getName())) {
                ejbRef.init(config);
                return ejbRef;
            }
        }
        // create
        EjbRef ejbRef = new EjbRef(false);
        ejbRef.init(config);
        addEjbRef(ejbRef);
        return ejbRef;
    }

    ResourceRef initResourceRef(javax.annotation.Resource config) {
        String name = config.name();
        for (ResourceRef resourceRef : resourceRefs) {
            if (name.equals(resourceRef.getName())) {
                resourceRef.init(config);
                return resourceRef;
            }
        }
        // create
        ResourceRef resourceRef = new ResourceRef();
        resourceRef.init(config);
        addResourceRef(resourceRef);
        return resourceRef;
    }

    ResourceRef initResourceRef(jakarta.annotation.Resource config) {
        String name = config.name();
        for (ResourceRef resourceRef : resourceRefs) {
            if (name.equals(resourceRef.getName())) {
                resourceRef.init(config);
                return resourceRef;
            }
        }
        ResourceRef resourceRef = new ResourceRef();
        resourceRef.init(config);
        addResourceRef(resourceRef);
        return resourceRef;
    }

    PersistenceContextRef initPersistenceContextRef(PersistenceContext config) {
        String name = config.name();
        if (name != null) {
            for (PersistenceContextRef persistenceContextRef : persistenceContextRefs) {
                if (name.equals(persistenceContextRef.getName())) {
                    persistenceContextRef.init(config);
                    return persistenceContextRef;
                }
            }
        }
        // create
        PersistenceContextRef persistenceContextRef = new PersistenceContextRef();
        persistenceContextRef.init(config);
        addPersistenceContextRef(persistenceContextRef);
        return persistenceContextRef;
    }

    PersistenceContextRef initPersistenceContextRef(jakarta.persistence.PersistenceContext config) {
        String name = config.name();
        if (name != null) {
            for (PersistenceContextRef persistenceContextRef : persistenceContextRefs) {
                if (name.equals(persistenceContextRef.getName())) {
                    persistenceContextRef.init(config);
                    return persistenceContextRef;
                }
            }
        }
        PersistenceContextRef persistenceContextRef = new PersistenceContextRef();
        persistenceContextRef.init(config);
        addPersistenceContextRef(persistenceContextRef);
        return persistenceContextRef;
    }

    PersistenceUnitRef initPersistenceUnitRef(PersistenceUnit config) {
        String name = config.name();
        if (name != null) {
            for (PersistenceUnitRef persistenceUnitRef : persistenceUnitRefs) {
                if (name.equals(persistenceUnitRef.getName())) {
                    persistenceUnitRef.init(config);
                    return persistenceUnitRef;
                }
            }
        }
        // create
        PersistenceUnitRef persistenceUnitRef = new PersistenceUnitRef();
        persistenceUnitRef.init(config);
        addPersistenceUnitRef(persistenceUnitRef);
        return persistenceUnitRef;
    }

    PersistenceUnitRef initPersistenceUnitRef(jakarta.persistence.PersistenceUnit config) {
        String name = config.name();
        if (name != null) {
            for (PersistenceUnitRef persistenceUnitRef : persistenceUnitRefs) {
                if (name.equals(persistenceUnitRef.getName())) {
                    persistenceUnitRef.init(config);
                    return persistenceUnitRef;
                }
            }
        }
        PersistenceUnitRef persistenceUnitRef = new PersistenceUnitRef();
        persistenceUnitRef.init(config);
        addPersistenceUnitRef(persistenceUnitRef);
        return persistenceUnitRef;
    }

    ServiceRef initServiceRef(WebServiceRef config) {
        String name = config.name();
        if (name != null) {
            for (ServiceRef serviceRef : serviceRefs) {
                if (name.equals(serviceRef.getName())) {
                    serviceRef.init(config);
                    return serviceRef;
                }
            }
        }
        // create
        ServiceRef serviceRef = new ServiceRef();
        serviceRef.init(config);
        addServiceRef(serviceRef);
        return serviceRef;
    }

    /**
     * Reloads this context.
     */
    @Override public synchronized void reload() throws IOException, SAXException {
        Thread thread = Thread.currentThread();
        ClassLoader originalClassLoader = thread.getContextClassLoader();
        thread.setContextClassLoader(containerClassLoader);
        try {
            long t1 = System.currentTimeMillis();
            destroy();
            reset();
            load();
            init();
            long t2 = System.currentTimeMillis();
            events().info("info.reloaded_context")
                    .attr("context_path", contextPath)
                    .attr("elapsed_ms", (t2 - t1)).emit();
        } finally {
            thread.setContextClassLoader(originalClassLoader);
        }
    }

    /**
     * Initializes this context and all filters and servlets in it.
     *
     * @param gumdrop the runtime this context is starting under
     * @see SRV.9.12
     */
    public synchronized void init(Gumdrop gumdrop) {
        this.gumdrop = gumdrop;
        init();
    }

    /**
     * Initializes this context and all filters and servlets in it, using
     * the {@link Gumdrop} runtime captured by the most recent
     * {@link #init(Gumdrop)} call (or {@code null} if none was ever set,
     * e.g. in unit tests that construct a {@link Context} directly).
     * Used internally by {@link #reload()}.
     * @see SRV.9.12
     */
    public synchronized void init() {
        if (loadFailed) {
            // Half a web application is not one to start: its listeners,
            // filters and servlets would run against whatever had been
            // set up before the failure.
            return;
        }
        Thread thread = Thread.currentThread();
        ClassLoader originalClassLoader = thread.getContextClassLoader();
        ClassLoader containerClassLoader = Context.class.getClassLoader();
        ClassLoader contextClassLoader = getContextClassLoader();

        // Binding to JNDI must be done in the container classloader
        thread.setContextClassLoader(containerClassLoader);

        // JNDI
        // The InitialContext is established by the Container
        try {
            ServletInitialContext ctx = (ServletInitialContext) new InitialContext().lookup("");
            for (Resource resource : getResources()) {
                try {
                    resource.init();
                    String name = stripCompEnv(resource.getName());
                    String interfaceName = resource.getInterfaceName();
                    Object instance = resource.newInstance();
                    if (instance != null) {
                        ctx.bind("java:comp/env/" + name, interfaceName, instance);
                    }
                } catch (ServletException e) {
                    events().error("err.init_resource").thrown(e).emit();
                }
            }
            for (Injectable injectable : getInjectables()) {
                InjectionTarget it = injectable.getInjectionTarget();
                if (it != null) {
                    // Discover source for injection
                    Object source = injectable.resolve(ctx);
                    if (source != null) {
                        // Perform injection
                        String className = it.getClassName();
                        String name = it.getName();
                        try {
                            Class<?> t = contextClassLoader.loadClass(className);
                            Object target = t.getDeclaredConstructor().newInstance();
                            try {
                                Field field = t.getField(name);
                                field.set(target, source);
                            } catch (NoSuchFieldException e) {
                                Method[] methods = t.getMethods();
                                for (Method method : methods) {
                                    if (method.getName().equals(name)) {
                                        Class<?>[] mt = method.getParameterTypes();
                                        if (mt.length == 1 && mt[0].isAssignableFrom(source.getClass())) {
                                            method.invoke(target, source);
                                            break;
                                        }
                                    }
                                }
                            }
                        } catch (ClassNotFoundException | InstantiationException | IllegalAccessException | InvocationTargetException | NoSuchMethodException e) {
                            String message = Context.L10N.getString("err.init_resource");
                            JulWarnings.severe(Context.LOGGER, message, e);
                        }
                    }
                }
            }
        } catch (NamingException e) {
            String message = Context.L10N.getString("err.bind_resource");
            JulWarnings.severe(Context.LOGGER, message, e);
        }

        // Ensure that listener, filter, servlets, and lifecycle callbacks
        // operate in the context classloader
        thread.setContextClassLoader(contextClassLoader);

        // Init listeners
        for (ListenerDef listenerDef : listenerDefs) {
            EventListener listener = listenerDef.newInstance();
            addListener(listener);
        }
        // Inform servlet context listeners
        ServletContextEvent event = new ServletContextEvent(this);
        for (ServletContextListener l : servletContextListeners) {
            l.contextInitialized(event);
        }
        // Init filters
        for (FilterDef filterDef : filterDefs.values()) {
            try {
                Filter filter = filterDef.newInstance();
                filters.put(filterDef.name, filter);
            } catch (UnavailableException e) {
                if (e.isPermanent()) {
                    events().error("err.filter_permanently_unavailable")
                            .attr("name", filterDef.name)
                            .thrown(e).emit();
                } else {
                    events().error("err.filter_temporarily_unavailable")
                            .attr("name", filterDef.name)
                            .attr("unavailable_seconds", e.getUnavailableSeconds())
                            .thrown(e).emit();
                }
            } catch (ServletException e) {
                events().error("err.init_filter").attr("name", filterDef.name).thrown(e).emit();
            }
        }
        // Init servlets in loadOnStartup order
        List<ServletDef> loadableServletDefs = new ArrayList<ServletDef>(servletDefs.values());
        Collections.sort(loadableServletDefs);
        for (ServletDef servletDef : loadableServletDefs) {
            if (servletDef.loadOnStartup >= 0) {
                try {
                    Servlet servlet = servletDef.newInstance();
                    servlets.put(servletDef.name, servlet);
                } catch (UnavailableException e) {
                    if (e.isPermanent()) {
                        events().error("err.servlet_permanently_unavailable")
                                .attr("name", servletDef.name)
                                .thrown(e).emit();
                    } else {
                        events().error("err.servlet_temporarily_unavailable")
                                .attr("name", servletDef.name)
                                .attr("unavailable_seconds", e.getUnavailableSeconds())
                                .thrown(e).emit();
                    }
                } catch (ServletException e) {
                    events().error("err.init_servlet")
                            .attr("name", servletDef.name)
                            .thrown(e).emit();
                }
            }
        }

        // Post-construct
        for (LifecycleCallback postConstruct : postConstructs) {
            postConstruct.execute();
        }

        // Register with cluster (or re-register with new UUID after reload)
        // This triggers other nodes to replicate their sessions to us
        if (distributable) {
            sessionManager.regenerateContextUuid();
            container.registerContextWithCluster(this);
        }

        thread.setContextClassLoader(originalClassLoader);
        initialized = true;
        startSessionSweepTimer();
    }

    /**
     * This is necessary because all JNDI names are supposed to be relative
     * to java:comp/env/
     * However some deployment descriptor authors like to put the absolute
     * java: name for resources when defining them. So make it relative
     * here.
     */
    static String stripCompEnv(String jndiName) {
        return jndiName.startsWith("java:comp/env/") ? jndiName.substring(14) : jndiName;
    }

    /**
     * Destroys this context and all filters and servlets in it.
     */
    public synchronized void destroy() {
        Thread thread = Thread.currentThread();
        ClassLoader loader = thread.getContextClassLoader();
        thread.setContextClassLoader(getContextClassLoader());

        // Unregister from cluster before invalidating sessions
        // This prevents session removal notifications being sent to cluster
        container.unregisterContextFromCluster(this);

        cancelSessionSweepTimer();
        invalidateSessions(true);

        // Pre-destroy
        for (LifecycleCallback preDestroy : preDestroys) {
            preDestroy.execute();
        }

        // Destroy servlets
        for (Servlet servlet : servlets.values()) {
            servlet.destroy();
        }
        // Destroy filters
        for (Filter filter : filters.values()) {
            filter.destroy();
        }
        // Inform servlet context listeners
        ServletContextEvent event = new ServletContextEvent(this);
        for (ServletContextListener l : servletContextListeners) {
            l.contextDestroyed(event);
        }

        // Close JNDI resources
        for (Resource resource : getResources()) {
            resource.close();
        }

        closeResourceCaches();

        thread.setContextClassLoader(loader);
        initialized = false;
    }

    void invalidateSessions(boolean force) {
        long now = System.currentTimeMillis();
        // Throttle to at most once per second unless forced (e.g. on
        // destroy()). The condition previously read the other way round
        // ("now - sessionsLastInvalidated < 1000" was written as
        // "sessionsLastInvalidated + 1000 < now"), so it returned early
        // once *more* than a second had passed rather than less - after
        // the first second of uptime this branch was permanently true,
        // sessionsLastInvalidated was never reassigned, and
        // invalidateExpiredSessions() never ran again for the life of the
        // process. Sessions accumulated forever.
        if (!force && now - sessionsLastInvalidated < SESSION_SWEEP_INTERVAL_MS) {
            return;
        }
        sessionsLastInvalidated = now;
        sessionManager.invalidateExpiredSessions();
    }

    /**
     * Starts the periodic session-expiry sweep timer (issue #311). Sweeps
     * run off the request path so {@link #getRequestDispatcher} never holds
     * the context lock while iterating every live session.
     */
    private void startSessionSweepTimer() {
        scheduleNextSessionSweep(SESSION_SWEEP_INTERVAL_MS);
    }

    private void scheduleNextSessionSweep(final long intervalMs) {
        if (gumdrop == null) {
            return;
        }
        sessionSweepTimer = gumdrop.scheduleTimer(null, intervalMs,
                new Runnable() {
                    @Override
                    public void run() {
                        if (!initialized) {
                            return;
                        }
                        sessionsLastInvalidated = System.currentTimeMillis();
                        sessionManager.invalidateExpiredSessions();
                        if (initialized) {
                            scheduleNextSessionSweep(intervalMs);
                        }
                    }
                });
    }

    private void cancelSessionSweepTimer() {
        if (sessionSweepTimer != null) {
            sessionSweepTimer.cancel();
            sessionSweepTimer = null;
        }
    }

    public void addRealm(String name, Realm realm) {
        realms.put(name, realm);
    }

    public void addResource(Resource resource) {
        if (resource instanceof DataSourceDef) {
            addDataSourceDef((DataSourceDef) resource);
        } else if (resource instanceof MailSession) {
            addMailSession((MailSession) resource);
        } else if (resource instanceof JmsConnectionFactory) {
            addJmsConnectionFactory((JmsConnectionFactory) resource);
        } else if (resource instanceof JmsDestination) {
            addJmsDestination((JmsDestination) resource);
        } else if (resource instanceof ConnectionFactory) {
            addConnectionFactory((ConnectionFactory) resource);
        } else if (resource instanceof AdministeredObject) {
            addAdministeredObject((AdministeredObject) resource);
        }
    }

    private ServletAuthenticationProvider authenticationProvider;

    /**
     * The provider answering this context's HTTP authentication. There is
     * one for the context, since a Digest answer comes in a later request
     * than the nonce it must be checked against.
     */
    synchronized ServletAuthenticationProvider authenticationProvider() {
        if (authenticationProvider == null) {
            authenticationProvider = new ServletAuthenticationProvider(this);
        }
        return authenticationProvider;
    }

    Realm getRealm(String name) {
        Realm realm = realms.get(name);
        if (realm == null && container != null) {
            realm = container.realms.get(name);
        }
        return realm;
    }

    /**
     * The loop servlet-initiated realm calls run on. A realm that talks to a
     * directory needs one; the servlet worker that asks waits for the answer
     * (see {@link RealmAwait}), the loop never does.
     */
    SelectorLoop realmLoop() {
        Gumdrop runtime = gumdrop;
        return (runtime != null) ? runtime.nextWorkerLoop() : null;
    }

    /** The named realm bound to a loop for a call from a servlet worker, or null. */
    private Realm realmForServlet(String realmName) {
        Realm realm = getRealm(realmName);
        if (realm == null) {
            return null;
        }
        return realm.forSelectorLoop(realmLoop());
    }

    /**
     * Verifies a password against the realm (preferred method). The calling
     * servlet worker waits for the realm's answer.
     */
    boolean passwordMatch(String realmName, String username, String password) {
        Realm realm = realmForServlet(realmName);
        if (realm == null) {
            return false;
        }
        RealmAwait<Boolean> answer = new RealmAwait<Boolean>();
        realm.passwordMatch(username, password, answer);
        Boolean matched = answer.await();
        return matched != null && matched.booleanValue();
    }

    /**
     * Gets the H(A1) hash for HTTP Digest Authentication. The calling
     * servlet worker waits for the realm's answer.
     */
    String getDigestHA1(String realmName, String username) {
        Realm realm = realmForServlet(realmName);
        if (realm == null) {
            return null;
        }
        RealmAwait<String> answer = new RealmAwait<String>();
        realm.getDigestHA1(username, realmName, answer);
        return answer.await();
    }

    /**
     * Used by the request (principal) to determine role membership. The
     * calling servlet worker waits for the realm's answer.
     */
    boolean isUserInRole(String realmName, String username, String roleName) {
        Realm realm = realmForServlet(realmName);
        if (realm == null) {
            return false;
        }
        RealmAwait<Boolean> answer = new RealmAwait<Boolean>();
        realm.isUserInRole(username, roleName, answer);
        Boolean has = answer.await();
        return has != null && has.booleanValue();
    }

    /**
     * Gets a session by ID.
     * @param id the session ID
     * @return the session, or null if not found
     */
    HttpSession getSession(String id) {
        return sessionManager.getSession(id);
    }

    /**
     * Removes a session.
     * @param id the session ID
     */
    void removeSession(String id) {
        sessionManager.removeSession(id);
    }

    /**
     * Returns the session manager for this context.
     * @return the session manager
     */
    public SessionManager getSessionManager() {
        return sessionManager;
    }

    /**
     * Ensure that one and only one context classloader is used to load all
     * servlets and the classes they reference (SRV.3.7).
     */
    @Override
    public ClassLoader getContextClassLoader() {
        return contextClassLoader;
    }

    Servlet loadServlet(ServletDef servletDef) throws ServletException {
        String name = servletDef.name;
        Servlet servlet = servlets.get(name);
        if (servlet == null) {
            if (servletDef.unavailableUntil == -1L) { // permanently out of action
                String message = MessageFormat.format(L10N.getString("err.servlet_permanently_unavailable"), servletDef.name);
                throw new UnavailableException(message);
            } else if (servletDef.unavailableUntil > 0L) {
                // We will not try to initialize the servlet yet
                int seconds = (int) ((servletDef.unavailableUntil - System.currentTimeMillis()) / 1000L);
                String message = MessageFormat.format(L10N.getString("err.servlet_temporarily_unavailable"), servletDef.name, seconds);
                throw new UnavailableException(message, seconds);
            } else {
                servlet = servletDef.newInstance();
                servlets.put(name, servlet);
            }
        }
        return servlet;
    }

    Filter loadFilter(FilterDef filterDef) throws ServletException {
        String name = filterDef.name;
        Filter filter = filters.get(name);
        if (filter == null) {
            if (filterDef.unavailableUntil == -1L) { // permanently out of action
                String message = MessageFormat.format(L10N.getString("err.filter_permanently_unavailable"), filterDef.name);
                throw new UnavailableException(message);
            } else if (filterDef.unavailableUntil > 0L) {
                // We will not try to initialize the filter yet
                int seconds = (int) ((filterDef.unavailableUntil - System.currentTimeMillis()) / 1000L);
                String message = MessageFormat.format(L10N.getString("err.filter_temporarily_unavailable"), filterDef.name, seconds);
                throw new UnavailableException(message, seconds);
            } else {
                filter = filterDef.newInstance();
                filters.put(name, filter);
            }
        }
        return filter;
    }

    /**
     * Returns the encoding specified for the given locale in the deployment
     * descriptor.
     */
    String getEncoding(Locale locale) {
        String ret = localeEncodingMappings.get(locale.toString());
        if (ret == null) {
            ret = localeEncodingMappings.get(locale.getLanguage());
        }
        return ret;
    }

    // -- ServletContext --

    @Override public ServletContext getContext(String uripath) {
        return container.getContext(uripath);
    }

    @Override public String getContextPath() {
        return contextPath;
    }

    @Override public int getMajorVersion() {
        return 6;
    }

    @Override public int getMinorVersion() {
        return 1;
    }

    @Override public String getMimeType(String file) {
        for (MimeMapping mimeMapping : mimeMappings) {
            if (file.endsWith(mimeMapping.extension)) {
                return mimeMapping.mimeType;
            }
        }
        return null;
    }

    @Override public Set<String> getResourcePaths(String path) {
        return getResourcePaths(path, true);
    }

    /**
     * Validates a servlet context resource path and returns a normalized entry path
     * relative to the web application root (no leading slash, {@code /} separators),
     * or {@code null} if the path is invalid or escapes the root.
     *
     * @param servletPath context-relative path starting with {@code /}
     * @param directoryListing {@code true} when resolving a directory for
     *        {@link #getResourcePaths}; the returned entry path ends with {@code /}
     */
    private String safeResourceEntryPath(String servletPath, boolean directoryListing) {
        if (servletPath == null || servletPath.isEmpty()) {
            return null;
        }
        if (servletPath.indexOf('\0') >= 0) {
            return null;
        }
        if (servletPath.charAt(0) != '/') {
            servletPath = "/" + servletPath;
        }
        boolean trailingSlash = servletPath.endsWith("/");
        if (trailingSlash) {
            servletPath = servletPath.substring(0, servletPath.length() - 1);
            if (servletPath.isEmpty()) {
                servletPath = "/";
            }
        } else if (directoryListing) {
            return null;
        }

        String relative = servletPath.substring(1);
        String[] parts = relative.isEmpty() ? new String[0] : relative.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (".".equals(part) || "..".equals(part) || part.contains("..")) {
                return null;
            }
        }

        if (Files.isDirectory(root)) {
            try {
                Path rootPath = root.toRealPath();
                Path resolved = rootPath;
                for (String part : parts) {
                    if (!part.isEmpty()) {
                        resolved = resolved.resolve(part);
                    }
                }
                resolved = resolved.normalize();
                if (!resolved.startsWith(rootPath)) {
                    return null;
                }
                if (Files.exists(resolved)) {
                    // A file system that ignores case, or otherwise finds a
                    // file by another name, must not: security constraints
                    // are matched against the name in the request. Links are
                    // not followed here, so a symbolic link keeps its name.
                    if (!entryName(rootPath.relativize(resolved.toRealPath(LinkOption.NOFOLLOW_LINKS)))
                            .equals(entryName(rootPath.relativize(resolved)))) {
                        return null;
                    }
                    Path realPath = resolved.toRealPath();
                    if (!realPath.startsWith(rootPath)) {
                        return null;
                    }
                    resolved = realPath;
                }
                Path relativePath = rootPath.relativize(resolved);
                String entry = entryName(relativePath);
                if (directoryListing) {
                    return entry.isEmpty() ? "" : entry + "/";
                }
                return entry.isEmpty() ? null : entry;
            } catch (IOException e) {
                return null;
            }
        }

        if (!directoryListing && trailingSlash) {
            return null;
        }
        String separator = root.getFileSystem().getSeparator();
        String entry = relative;
        if (!"/".equals(separator)) {
            entry = relative.replace(separator.charAt(0), '/');
        }
        if (directoryListing) {
            return entry.isEmpty() ? "" : entry + "/";
        }
        return entry.isEmpty() ? null : entry;
    }

    /**
     * Resolves an entry path returned by {@link #safeResourceEntryPath}
     * against the exploded web application root. The entry path has
     * already been validated, so the containment check here cannot fail
     * for a well-formed caller; it exists as defence in depth and so the
     * resolution is self-evidently confined to the root.
     *
     * @return the resolved path, or null if it would lie outside the root
     */
    private Path resolveEntry(String entryPath) {
        Path base = root.normalize();
        Path resolved = base.resolve(entryPath).normalize();
        if (!resolved.startsWith(base)) {
            return null;
        }
        return resolved;
    }

    /**
     * Returns a relative path's names joined with '/', independent of the
     * separator of the file system the path belongs to.
     */
    private static String entryName(Path relativePath) {
        StringBuilder buf = new StringBuilder();
        for (Path name : relativePath) {
            String part = name.toString();
            if (part.isEmpty()) {
                continue;
            }
            if (buf.length() > 0) {
                buf.append('/');
            }
            buf.append(part);
        }
        return buf.toString();
    }

    /**
     * @param searchJars if false, ignore resources in the
     * META-INF/resources subdirectory of JARs in the /WEB-INF/lib
     * directory (Servlet 3.0 spec section 4.6)
     */
    Set<String> getResourcePaths(String path, boolean searchJars) {
        if (path == null || "".equals(path)) {
            return null;
        }
        if (path.charAt(0) != '/') {
            // it must start with /
            path = "/" + path;
        }
        if (!path.endsWith("/")) {
            // this is a "directory"
            path = path + "/";
        }
        String entryPath = safeResourceEntryPath(path, true);
        if (entryPath == null) {
            return null;
        }
        String libPath = "WEB-INF/lib/";
        Set<String> ret = new LinkedHashSet<>();
        List<String> libJarFiles = new ArrayList<>(); // lib jars to search META-INF/resources
        if (Files.isDirectory(root)) {
            Path dir = resolveEntry(entryPath);
            // Check file entries in root
            if (dir != null && Files.isDirectory(dir)) { // may not be a directory
                try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
                    for (Path child : children) {
                        String entry = child.getFileName().toString();
                        if (Files.isDirectory(child)) {
                            ret.add(path + entry + "/");
                        } else {
                            ret.add(path + entry);
                        }
                    }
                } catch (IOException e) {
                    // unreadable: treat as having no entries
                }
            }
            // Check entries in jars in WEB-INF/lib
            addLibJars(libJarFiles, libPath);
        } else { // war file
            try {
                WarIndex index = getWarIndex();
                Set<String> children = index.childrenByDir.get(entryPath);
                if (children != null) {
                    for (String entry : children) {
                        ret.add("/" + entry);
                    }
                }
                libJarFiles.addAll(index.libJarEntryNames);
            } catch (IOException e) {
                events().error("err.reading_jar").attr("jar", String.valueOf(root)).thrown(e).emit();
            }
        }
        if (searchJars) {
            // Search resources in lib jar files (Servlet 3.0 spec section 4.6)
            String prefix = "META-INF/resources" + path;
            for (String libJar : libJarFiles) {
                try {
                    Archive jarFile = getLibArchive(libJar);
                    for (String entryName : jarFile.entryNames()) {
                        // Reject a malicious/malformed lib-jar entry (e.g.
                        // containing "../") here, at the point the
                        // untrusted archive-entry name is first read - same
                        // guard as getWarIndex() for the WAR's own entries
                        // (issue #173: this second, separate archive scan
                        // was missed by that earlier fix).
                        if (!isSafeArchiveEntryName(entryName)) {
                            continue;
                        }
                        if (entryName.startsWith(prefix)) {
                            String tail = entryName.substring(prefix.length());
                            int si = tail.indexOf('/');
                            if (si != -1) {
                                tail = tail.substring(0, si + 1);
                            }
                            if (tail.length() > 0) {
                                ret.add(path + tail);
                            }
                        }
                    }
                } catch (IOException e) {
                    events().error("err.reading_jar").attr("jar", libJar).thrown(e).emit();
                }
            }
        }
        return ret.isEmpty() ? null : ret;
    }

    /**
     * Search the given lib jar files and add any entries in their
     * WEB/INF/resources/ directory to the given collection.
     */
    private void searchJars(Collection<String> acc, List<String> libJarFiles, String path) {
    }

    /**
     * This will return a <code>resource:</code> URL. You can open a
     * connection to this URL to see its size and date and read its
     * contents. If you just want to read the contents, use @link
     * #getResourceAsStream(String) as this is more efficient.
     * @param path the path to the resource within this context
     */
    @SuppressWarnings("deprecation") // resource: URLs have no handler for URI.toURL
    @Override public URL getResource(String path) throws MalformedURLException {
        boolean found = false;
        if (path == null || "".equals(path)) {
            return null;
        }
        if (path.charAt(0) != '/') {
            // it must start with /
            path = "/" + path;
        }
        if (path.endsWith("/")) {
            // it can't end with /
            return null;
        }
        String entryPath = safeResourceEntryPath(path, false);
        if (entryPath == null) {
            return null;
        }
        String libPath = "WEB-INF/lib/";
        List<String> libJarFiles = new ArrayList<>(); // lib jars to search META-INF/resources
        if (Files.isDirectory(root)) {
            Path file = resolveEntry(entryPath);
            if (file != null && Files.isRegularFile(file)) {
                found = true;
            } else {
                // Check entries in jars in WEB-INF/lib
                addLibJars(libJarFiles, libPath);
            }
        } else { // war file
            try {
                Archive warFile = getWarArchive();
                if (warFile.contains(entryPath)) {
                    // entry in root
                    found = true;
                } else {
                    libJarFiles.addAll(getWarIndex().libJarEntryNames);
                }
            } catch (IOException e) {
                events().error("err.reading_jar").attr("jar", String.valueOf(root)).thrown(e).emit();
            }
        }
        if (!found) {
            // Search resources in lib jar files (Servlet 3.0 spec section
            // 4.6: META-INF/resources/, matching getResourceAsStream and
            // getResourcePaths below - this used the wrong "WEB-INF/
            // resources/" prefix before, so this branch could never
            // actually find anything).
            entryPath = "META-INF/resources/" + entryPath;
            for (String libJar : libJarFiles) {
                try {
                    Archive jarFile = getLibArchive(libJar);
                    if (jarFile.contains(entryPath)) {
                        found = true;
                        break;
                    }
                } catch (IOException e) {
                    events().error("err.reading_jar").attr("jar", libJar).thrown(e).emit();
                }
            }
            if (!found) {
                return null;
            }
        }
        // URL host cannot have leading slash
        String host = contextPath.startsWith("/") ? contextPath.substring(1) : contextPath;
        return new URL("resource", host, path);
    }

    /**
     * Separates the resource path of a library jar from the name of an
     * entry inside it, in the path of a {@code resource:} URL.
     */
    static final String LIB_ENTRY_SEPARATOR = "!/";

    /**
     * Returns the URL of an entry of a jar in WEB-INF/lib. Such a URL is
     * for the web application's class loader to hand out: it is resolved
     * by {@link ResourceURLConnection}, not by {@link #getResource}.
     *
     * @param jarPath the resource path of the jar, with leading '/'
     * @param entryName the name of the entry in the jar
     */
    @SuppressWarnings("deprecation") // resource: URLs have no handler for URI.toURL
    URL libEntryUrl(String jarPath, String entryName) throws MalformedURLException {
        // URL host cannot have leading slash
        String host = contextPath.startsWith("/") ? contextPath.substring(1) : contextPath;
        return new URL("resource", host, jarPath + LIB_ENTRY_SEPARATOR + entryName);
    }

    /**
     * Returns an InputStream from which the given resource's contents can
     * be read, or null if the resource is not valid in this context.
     * @param path the path to the resource within this context
     */
    @Override public InputStream getResourceAsStream(String path) {
        if (path == null || "".equals(path)) {
            return null;
        }
        if (path.charAt(0) != '/') {
            // it must start with /
            path = "/" + path;
        }
        if (path.endsWith("/")) {
            // it can't end with /
            return null;
        }
        String entryPath = safeResourceEntryPath(path, false);
        if (entryPath == null) {
            return null;
        }
        String libPath = "WEB-INF/lib/";
        List<String> libJarFiles = new ArrayList<>(); // lib jars to search META-INF/resources
        try {
            if (Files.isDirectory(root)) {
                Path file = resolveEntry(entryPath);
                if (file != null && Files.isRegularFile(file)) {
                    return Files.newInputStream(file);
                } else {
                    // Check entries in jars in WEB-INF/lib
                    addLibJars(libJarFiles, libPath);
                }
            } else { // war file
                // Probe via the shared, kept-open archive first (a fast
                // central-directory index lookup, not a reopen or
                // enumeration); only open a dedicated handle - which the
                // returned stream takes ownership of and closes -
                // once we know there is actually a hit.
                Archive cachedWar = getWarArchive();
                if (cachedWar.contains(entryPath)) {
                    // NB we cannot auto-close the archive, the stream owns it
                    return cachedWar.streamOwned(entryPath);
                }
                libJarFiles.addAll(getWarIndex().libJarEntryNames);
            }
            // Nothing matched so far
            // Search resources in lib jar files (Servlet 3.0 spec section 4.6)
            String jarResourcePath = "META-INF/resources/" + entryPath;
            for (String libJar : libJarFiles) {
                Archive cachedJar = getLibArchive(libJar);
                if (cachedJar.contains(jarResourcePath)) {
                    // NB we cannot auto-close it, the stream owns its handle
                    return cachedJar.streamOwned(jarResourcePath);
                }
            }
        } catch (IOException e) {
            events().error("err.reading_jar").attr("jar", String.valueOf(root)).thrown(e).emit();
        }
        return null;
    }

    /**
     * Adds the resource paths of the {@code .jar} files directly inside the
     * given directory of an exploded context.
     *
     * @param acc receives the jar resource paths ({@code WEB-INF/lib/x.jar})
     * @param libPath the lib directory, relative to the root, with trailing '/'
     */
    private void addLibJars(List<String> acc, String libPath) {
        Path dir = root.resolve(libPath);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(dir)) {
            for (Path jar : jars) {
                String entry = jar.getFileName().toString();
                if (entry.toLowerCase().endsWith(".jar")) {
                    acc.add(libPath + entry);
                }
            }
        } catch (IOException e) {
            // unreadable: treat as having no lib jars
        }
    }

    @Override public RequestDispatcher getRequestDispatcher(String path) {
        // Strip anchor
        int hi = path.indexOf('#');
        if (hi != -1) {
            path = path.substring(0, hi);
        }
        // Extract query-string
        String queryString = null;
        int qi = path.indexOf('?');
        if (qi != -1) {
            queryString = path.substring(qi + 1);
            path = path.substring(0, qi);
        }
        return getDispatcherForPath(path, queryString);
    }

    /**
     * Returns the dispatcher for a decoded path within this context. Unlike
     * {@link #getRequestDispatcher}, nothing in the path is taken to start a
     * query string or fragment: a request path may contain {@code ?} or
     * {@code #} that was encoded when it was sent.
     */
    ContextRequestDispatcher getDispatcherForPath(String path, String queryString) {
        // Locate the target servlet. Take a snapshot of welcomeFiles while
        // holding the lock so the disk-probing fallback below (which may
        // need it again) doesn't race with a concurrent reload() mutating
        // the live list in place. matchServletMapping itself no longer
        // needs this (or any) lock (issue #302): it reads an
        // already-built, effectively-immutable ServletMappingIndex.
        ServletMatch match = new ServletMatch();
        List<String> welcomeFilesSnapshot;
        synchronized (this) {
            welcomeFilesSnapshot = new ArrayList<>(welcomeFiles);
        }
        matchServletMapping(path, match);
        if (match.servletDef == null) {
            for (String welcomeFile : welcomeFilesSnapshot) {
                String welcomePath = path + welcomeFile;
                matchServletMapping(welcomePath, match);
                if (match.servletDef != null) {
                    break;
                }
            }
        }

        // 4. default servlet if none match
        if (match.servletDef == null) {
            match.servletDef = defaultServletDef;
            match.mappingMatch = MappingMatch.DEFAULT;
            match.matchValue = "";
            match.pattern = "/";
            // Servlet 6.1 section 12.2: for the default servlet the
            // servlet path is the whole request path and there is no path
            // info. Security constraints are matched against their
            // concatenation, so it must be the path that is served.
            match.servletPath = path;
            match.pathInfo = null;
            // DefaultServlet will just look for resources via getResource.
            // Ensure that if the resource doesn't exist we try welcome
            // files. This probes the filesystem/JAR entries, so it is
            // deliberately done outside the context-wide lock (#121):
            // holding it here would block every other request's
            // servlet/filter lookups on this context for the duration of
            // the disk I/O.
            try {
                URL resource = getResource(path);
                if (resource == null) {
                    String pathDir = path.endsWith("/") ? path : path + "/";
                    for (String welcomeFile : welcomeFilesSnapshot) {
                        String welcomePath = pathDir + welcomeFile;
                        resource = getResource(welcomePath);
                        if (resource != null) {
                            path = welcomePath;
                            match.servletPath = path;
                            break;
                        }
                    }
                }
            } catch (MalformedURLException e) {
                RuntimeException e2 = new RuntimeException();
                e2.initCause(e);
                throw e2;
            }
        }
        ServletDef servletDef = match.servletDef;
        String servletPath = match.servletPath;
        String pathInfo = match.pathInfo;

        // Locate applicable filters. Every mapping that matches -- by
        // servlet name or by any of its URL patterns -- contributes, so
        // (unlike servlet mapping) this consults every applicable bucket
        // of the index rather than picking one winner; requestFilters
        // dedupes by FilterDef. No lock needed, for the same reason as
        // matchServletMapping above (issue #302).
        Map<FilterDef,FilterMatch> requestFilters = new LinkedHashMap<>();
        List<FilterMatch> filterMatches = new ArrayList<>();
        FilterMappingIndex filterIndex = filterMappingIndex();
        List<FilterMapping> byServletName = filterIndex.byServletName.get(servletDef);
        if (byServletName != null) {
            for (FilterMapping filterMapping : byServletName) {
                requestFilters.put(filterMapping.filterDef,
                        new FilterMatch(filterMapping.filterDef, filterMapping, MappingMatch.EXACT));
            }
        }
        List<FilterMapping> exactMatches = filterIndex.exact.get(path);
        if (exactMatches != null) {
            for (FilterMapping filterMapping : exactMatches) {
                requestFilters.put(filterMapping.filterDef,
                        new FilterMatch(filterMapping.filterDef, filterMapping, MappingMatch.EXACT));
            }
        }
        for (FilterMapping filterMapping : filterIndex.prefix) {
            for (String pattern : filterMapping.urlPatterns) {
                if (ResourceCollection.matchesPrefix(pattern, path)) {
                    requestFilters.put(filterMapping.filterDef,
                            new FilterMatch(filterMapping.filterDef, filterMapping, MappingMatch.PATH));
                    break;
                }
            }
        }
        for (FilterMapping filterMapping : filterIndex.extension) {
            for (String pattern : filterMapping.urlPatterns) {
                if (pattern.startsWith("*.") && path.endsWith(pattern.substring(1))) {
                    requestFilters.put(filterMapping.filterDef,
                            new FilterMatch(filterMapping.filterDef, filterMapping, MappingMatch.EXTENSION));
                    break;
                }
            }
        }
        // Build list of filter matches in filter order
        for (FilterDef filterDef : filterDefs.values()) {
            FilterMatch filterMatch = requestFilters.get(filterDef);
            if (filterMatch != null) { // requestFilters contains this filter
                filterMatches.add(filterMatch);
            }
        }
        return new ContextRequestDispatcher(this, match, queryString, filterMatches, false);
    }

    /**
     * Returns the current {@link ServletMappingIndex}, building it (under
     * {@code synchronized(this)}) on first use or after a {@link #reset()}
     * invalidated the previous one. See the index class's own javadoc, and
     * the {@code servletMappingIndex} field's, for why this is lazy rather
     * than built at one fixed point in the deploy lifecycle, and why the
     * double-checked read is safe with no lock on the fast path.
     */
    private ServletMappingIndex servletMappingIndex() {
        ServletMappingIndex index = servletMappingIndex;
        if (index != null) {
            return index;
        }
        synchronized (this) {
            index = servletMappingIndex;
            if (index == null) {
                index = ServletMappingIndex.build(servletMappings, defaultServletDef);
                servletMappingIndex = index;
            }
            return index;
        }
    }

    /**
     * As {@link #servletMappingIndex()}, for {@link FilterMappingIndex}.
     */
    private FilterMappingIndex filterMappingIndex() {
        FilterMappingIndex index = filterMappingIndex;
        if (index != null) {
            return index;
        }
        synchronized (this) {
            index = filterMappingIndex;
            if (index == null) {
                index = FilterMappingIndex.build(filterMappings);
                filterMappingIndex = index;
            }
            return index;
        }
    }

    /**
     * As {@link #servletMappingIndex()}, for {@link SecurityConstraintIndex}.
     */
    SecurityConstraintIndex securityConstraintIndex() {
        SecurityConstraintIndex index = securityConstraintIndex;
        if (index != null) {
            return index;
        }
        synchronized (this) {
            index = securityConstraintIndex;
            if (index == null) {
                index = SecurityConstraintIndex.build(securityConstraints);
                securityConstraintIndex = index;
            }
            return index;
        }
    }

    void matchServletMapping(String path, ServletMatch match) {
        ServletMappingIndex index = servletMappingIndex();

        ServletDef exactDef = index.exact.get(path);
        if (exactDef != null) {
            match.servletDef = exactDef;
            match.servletPath = path;
            match.pathInfo = null;
            if ("/".equals(path)) {
                match.mappingMatch = MappingMatch.CONTEXT_ROOT;
                match.matchValue = "";
                match.pattern = "";
            } else {
                match.mappingMatch = MappingMatch.EXACT;
                match.matchValue = path.substring(1);
                match.pattern = path;
            }
            return;
        }

        Map.Entry<String, ServletDef> prefixMatch = index.longestPrefixMatch(path);
        if (prefixMatch != null) {
            match.servletDef = prefixMatch.getValue();
            match.servletPath = prefixMatch.getKey();
            match.pathInfo = path.substring(prefixMatch.getKey().length());
            if (match.pathInfo.length() == 0) {
                match.pathInfo = null;
            }
            match.mappingMatch = MappingMatch.PATH;
            match.matchValue = (match.pathInfo == null) ? "" : match.pathInfo.substring(1);
            match.pattern = prefixMatch.getKey() + "/*";
            return;
        }

        for (Map.Entry<String, ServletDef> entry : index.extension.entrySet()) {
            String pattern = entry.getKey();
            if (path.endsWith(pattern.substring(1))) {
                match.servletDef = entry.getValue();
                match.servletPath = path;
                match.pathInfo = null;
                match.mappingMatch = MappingMatch.EXTENSION;
                // the pattern is "*" and the extension: the value is the
                // path up to the extension, without its leading slash
                int extensionStart = path.length() - (pattern.length() - 1);
                match.matchValue = path.substring(1, extensionStart);
                match.pattern = pattern;
                return;
            }
        }
    }

    @Override public synchronized RequestDispatcher getNamedDispatcher(String name) {
        ServletDef servletDef = servletDefs.get(name);
        if (servletDef != null) {
            // Discover all the filterDefs with a mapping matching this
            // servlet name
            List<FilterMatch> filterMatches = new ArrayList<>();
            for (FilterMapping filterMapping : filterMappings) {
                if (filterMapping.servletNames.contains(name)) {
                    filterMatches.add(new FilterMatch(filterMapping.filterDef, filterMapping, MappingMatch.EXACT));
                }
            }
            // construct a ServletMatch
            ServletMatch match = new ServletMatch();
            match.servletDef = servletDef;
            match.mappingMatch = MappingMatch.EXACT;
            return new ContextRequestDispatcher(this, match, null, filterMatches, true);
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    public Servlet getServlet(String name) throws ServletException {
        return null; // deprecated, removed from Servlet API 6.0
    }

    @SuppressWarnings("deprecation")
    public Enumeration<Servlet> getServlets() {
        return new IteratorEnumeration<Servlet>(); // deprecated, removed from Servlet API 6.0
    }

    @SuppressWarnings("deprecation")
    public Enumeration<String> getServletNames() {
        return new IteratorEnumeration<String>(); // deprecated, removed from Servlet API 6.0
    }

    @Override public void log(String msg) {
        log(msg, null);
    }

    @SuppressWarnings("deprecation")
    public void log(Exception e, String msg) {
        log(msg, e);
    }

    @Override public void log(String msg, Throwable e) {
        if (e != null) {
            events().warn("log.servlet_context_warning").attr("message", msg).thrown(e).emit();
        } else {
            events().info("log.servlet_context_info").attr("message", msg).emit();
        }
    }

    @Override public String getRealPath(String path) {
        // Resources are served through the ServletContext resource API and
        // may not map to the filesystem; the spec permits null when no real
        // path is available (and exposing filesystem paths is undesirable).
        return null;
    }

    @Override public String getServerInfo() {
        return "gumdrop/" + Gumdrop.VERSION;
    }

    @Override public String getInitParameter(String name) {
        String ret = initParams.get(name);
        if (ret != null) {
            return ret;
        }
        InitParam initParam = contextParams.get(name);
        return (initParam != null) ? initParam.value : null;
    }

    @Override public Enumeration<String> getInitParameterNames() {
        Set<String> ret = new LinkedHashSet<>();
        ret.addAll(contextParams.keySet());
        ret.addAll(initParams.keySet());
        return new IteratorEnumeration<String>(ret);
    }

    @Override public boolean setInitParameter(String name, String value) {
        if (initParams.containsKey(name) || contextParams.containsKey(name)) {
            return false;
        }
        initParams.put(name, value);
        return true;
    }

    /**
     * Creates the temporary working directory (SRV.3.7.1) if it has not been
     * requested yet since the last reset and the application has not set or
     * removed the attribute itself.
     */
    private synchronized void materializeTempDir() {
        if (!tempDirPending) {
            return;
        }
        tempDirPending = false;
        try {
            // created in one step, readable only by this user
            File tmpDir = Files.createTempDirectory("gumdrop" + contextPath.replace('/', '_')).toFile();
            tmpDir.deleteOnExit();
            attributes.put(TEMPDIR_ATTRIBUTE, tmpDir);
        } catch (IOException e) {
            RuntimeException e2 = new RuntimeException();
            e2.initCause(e);
            throw e2;
        }
    }

    @Override public Object getAttribute(String name) {
        if (tempDirPending && TEMPDIR_ATTRIBUTE.equals(name)) {
            materializeTempDir();
        }
        return attributes.get(name);
    }

    @Override public Enumeration<String> getAttributeNames() {
        if (tempDirPending) {
            // list the temporary directory attribute without creating it
            Set<String> names = new LinkedHashSet<>(attributes.keySet());
            names.add(TEMPDIR_ATTRIBUTE);
            return new IteratorEnumeration<String>(names);
        }
        return new IteratorEnumeration<String>(attributes.keySet());
    }

    @Override public void setAttribute(String name, Object value) {
        if (tempDirPending && TEMPDIR_ATTRIBUTE.equals(name)) {
            materializeTempDir();
        }
        if (value == null) {
            removeAttribute(name);
        } else {
            Object oldValue = attributes.put(name, value);
            ServletContextAttributeEvent event = new ServletContextAttributeEvent(this, name, value);
            for (ServletContextAttributeListener l : servletContextAttributeListeners) {
                if (oldValue == null) {
                    l.attributeAdded(event);
                } else {
                    l.attributeReplaced(event);
                }
            }
        }
    }

    @Override public void removeAttribute(String name) {
        if (tempDirPending && TEMPDIR_ATTRIBUTE.equals(name)) {
            materializeTempDir();
        }
        Object oldValue = attributes.remove(name);
        ServletContextAttributeEvent event = new ServletContextAttributeEvent(this, name, oldValue);
        for (ServletContextAttributeListener l : servletContextAttributeListeners) {
            l.attributeRemoved(event);
        }
    }

    @Override public String getServletContextName() {
        return displayName;
    }

    public Servlet getDefaultServlet() {
        try {
            return loadServlet(defaultServletDef);
        } catch (ServletException e) {
            RuntimeException e2 = new RuntimeException();
            e2.initCause(e);
            throw e2;
        }
    }

    // -- 3.0 --

    public int getEffectiveMajorVersion() {
        return majorVersion;
    }

    public int getEffectiveMinorVersion() {
        return minorVersion;
    }

    public ServletRegistration.Dynamic addServlet(String servletName, String className) {
        if (initialized) {
            throw new IllegalStateException();
        }
        ServletDef servletDef = servletDefs.get(servletName);
        if (servletDef != null) {
            if (servletDef.className != null || servletDef.jspFile != null) {
                // already completely registered: the first one stands
                return null;
            }
            // declared without a class: this completes it
            servletDef.context = this;
            servletDef.className = className;
            return servletDef;
        }
        servletDef = new ServletDef();
        servletDef.context = this;
        servletDef.name = servletName;
        servletDef.className = className;
        addServletDef(servletDef);
        return servletDef;
    }

    public ServletRegistration.Dynamic addServlet(String servletName, Servlet servlet) {
        ServletRegistration.Dynamic registration = addServlet(servletName, servlet.getClass());
        if (registration != null) {
            ServletDef servletDef = (ServletDef) registration;
            servletDef.instance = servlet;
        }
        return registration;
    }

    /**
     * Returns whether a class may be registered with this context as a
     * servlet, filter or listener: a class the web application's class
     * loader resolves its name to. That is one of the application's own
     * classes, or one it sees through its parent, such as a servlet of a
     * library the container provides. A class of the container itself is
     * not one, as the loader does not resolve those; nor is a class of
     * the same name from some other loader.
     */
    private boolean isApplicationClass(Class<?> t) {
        if (t.getClassLoader() == contextClassLoader) {
            return true;
        }
        try {
            Class<?> resolved = contextClassLoader.loadClass(t.getName());
            return resolved == t;
        } catch (ClassNotFoundException e) {
            return false;
        } catch (LinkageError e) {
            return false;
        }
    }

    public ServletRegistration.Dynamic addServlet(String servletName, Class<? extends Servlet> t) {
        if (isApplicationClass(t)) {
            return addServlet(servletName, t.getName());
        } else {
            String message = MessageFormat.format(L10N.getString("err.bad_servlet"), t.getName());
            throw new SecurityException(message);
        }
    }

    @SuppressWarnings("unchecked") // the cast is guaranteed by servletDef.className == t.getName()
    public <T extends Servlet> T createServlet(Class<T> t) throws ServletException {
        if (isApplicationClass(t)) {
            // Find ServletDef by className
            ServletDef servletDef = null;
            for (ServletDef fd : servletDefs.values()) {
                if (fd.className.equals(t.getName())) {
                    servletDef = fd;
                    break;
                }
            }
            if (servletDef == null) {
                String message = MessageFormat.format(L10N.getString("err.servlet_not_registered"), t.getName());
                throw new SecurityException(message);
            }
            Servlet servlet = servlets.get(servletDef.name);
            if (servlet == null) {
                servlet = servletDef.newInstance();
                servlets.put(servletDef.name, servlet);
            }
            return (T) servlet;
        } else {
            String message = MessageFormat.format(L10N.getString("err.bad_servlet"), t.getName());
            throw new SecurityException(message);
        }
    }

    public ServletRegistration getServletRegistration(String servletName) {
        return servletDefs.get(servletName);
    }

    public Map<String, ? extends ServletRegistration> getServletRegistrations() {
        // Do not include defaultServlet
        Map<String,ServletDef> ret = new LinkedHashMap<>();
        for (ServletDef servletDef : servletDefs.values()) {
            if (servletDef.name != null) {
                ret.put(servletDef.name, servletDef);
            }
        }
        return Collections.unmodifiableMap(ret);
    }

    public FilterRegistration.Dynamic addFilter(String filterName, String className) {
        if (initialized) {
            throw new IllegalStateException();
        }
        FilterDef filterDef = filterDefs.get(filterName);
        if (filterDef != null) {
            if (filterDef.className != null) {
                // already completely registered: the first one stands
                return null;
            }
            // declared without a class: this completes it
            filterDef.context = this;
            filterDef.className = className;
            return filterDef;
        }
        filterDef = new FilterDef();
        filterDef.context = this;
        filterDef.name = filterName;
        filterDef.className = className;
        addFilterDef(filterDef);
        return filterDef;
    }

    public FilterRegistration.Dynamic addFilter(String filterName, Filter filter) {
        FilterRegistration.Dynamic registration = addFilter(filterName, filter.getClass());
        if (registration != null) {
            FilterDef filterDef = (FilterDef) registration;
            filterDef.instance = filter;
        }
        return registration;
    }

    public FilterRegistration.Dynamic addFilter(String filterName, Class<? extends Filter> t) {
        if (isApplicationClass(t)) {
            return addFilter(filterName, t.getName());
        } else {
            String message = MessageFormat.format(L10N.getString("err.bad_filter"), t.getName());
            throw new SecurityException(message);
        }
    }

    @SuppressWarnings("unchecked") // the cast is guaranteed by filterDef.className == t.getName()
    public <T extends Filter> T createFilter(Class<T> t) throws ServletException {
        if (isApplicationClass(t)) {
            // Find FilterDef by className
            FilterDef filterDef = null;
            for (FilterDef fd : filterDefs.values()) {
                if (fd.className.equals(t.getName())) {
                    filterDef = fd;
                    break;
                }
            }
            if (filterDef == null) {
                String message = MessageFormat.format(L10N.getString("err.filter_not_registered"), t.getName());
                throw new SecurityException(message);
            }
            Filter filter = filters.get(filterDef.name);
            if (filter == null) {
                filter = filterDef.newInstance();
                filters.put(filterDef.name, filter);
            }
            return (T) filter;
        } else {
            String message = MessageFormat.format(L10N.getString("err.bad_filter"), t.getName());
            throw new SecurityException(message);
        }
    }

    public FilterRegistration getFilterRegistration(String filterName) {
        return filterDefs.get(filterName);
    }

    public Map<String, ? extends FilterRegistration> getFilterRegistrations() {
        return Collections.unmodifiableMap(filterDefs);
    }

    @Override public SessionCookieConfig getSessionCookieConfig() {
        if (sessionConfig == null) {
            sessionConfig = new SessionConfig();
        }
        if (sessionConfig.cookieConfig == null) {
            sessionConfig.cookieConfig = new CookieConfig();
        }
        return sessionConfig.cookieConfig;
    }

    @Override public void setSessionTrackingModes(Set<SessionTrackingMode> set) {
        if (sessionConfig == null) {
            sessionConfig = new SessionConfig();
        }
        sessionConfig.trackingModes.clear();
        sessionConfig.trackingModes.addAll(set);
    }

    @Override public Set<SessionTrackingMode> getDefaultSessionTrackingModes() {
        return Collections.<SessionTrackingMode>emptySet();
    }

    @Override public Set<SessionTrackingMode> getEffectiveSessionTrackingModes() {
        return Collections.<SessionTrackingMode>emptySet();
    }

    @SuppressWarnings("unchecked") // caller is responsible for className naming an EventListener
    @Override public void addListener(String className) {
        try {
            addListener((Class<? extends EventListener>) Class.forName(className));
        } catch (ClassNotFoundException e) {
            throw (RuntimeException) new RuntimeException().initCause(e);
        }
    }

    @Override public void addListener(EventListener listener) {
        if (initialized) {
            throw new IllegalStateException();
        }
        // check classloader
        Class<?> t = listener.getClass();
        if (!isApplicationClass(t)) {
            String message = MessageFormat.format(L10N.getString("err.bad_listener"), t.getName());
            throw new SecurityException(message);
        }
        boolean match = false;
        if (listener instanceof ServletContextListener) {
            match = true;
            servletContextListeners.add((ServletContextListener) listener);
        }
        if (listener instanceof ServletContextAttributeListener) {
            match = true;
            servletContextAttributeListeners.add((ServletContextAttributeListener) listener);
        }
        if (listener instanceof HttpSessionListener) {
            match = true;
            sessionListeners.add((HttpSessionListener) listener);
        }
        if (listener instanceof HttpSessionIdListener) {
            match = true;
            sessionIdListeners.add((HttpSessionIdListener) listener);
        }
        if (listener instanceof HttpSessionAttributeListener) {
            match = true;
            sessionAttributeListeners.add((HttpSessionAttributeListener) listener);
        }
        if (listener instanceof HttpSessionActivationListener) {
            match = true;
            sessionActivationListeners.add((HttpSessionActivationListener) listener);
        }
        if (listener instanceof HttpSessionBindingListener) {
            match = true;
            sessionBindingListeners.add((HttpSessionBindingListener) listener);
        }
        if (listener instanceof ServletRequestListener) {
            match = true;
            servletRequestListeners.add((ServletRequestListener) listener);
        }
        if (listener instanceof ServletRequestAttributeListener) {
            match = true;
            servletRequestAttributeListeners.add((ServletRequestAttributeListener) listener);
        }
        if (!match) {
            throw new IllegalArgumentException();
        }
    }

    @Override public void addListener(Class<? extends EventListener> t) {
        try {
            addListener(createListener(t));
        } catch (ServletException e) {
            throw (RuntimeException) new RuntimeException().initCause(e);
        }
    }

    @SuppressWarnings("unchecked") // reloadedClass is verified assignable to listenerClass above
    @Override public <T extends EventListener> T createListener(Class<T> listenerClass) throws ServletException {
        try {
            // Check that listenerClass has been loaded by the
            // ContextClassLoader. If not, reload it
            ClassLoader lcl = listenerClass.getClassLoader();
            if (lcl != contextClassLoader) {
                String name = listenerClass.getName();
                Class<?> loadedClass = contextClassLoader.loadClass(name);
                if (!listenerClass.isAssignableFrom(loadedClass)) {
                    String message = MessageFormat.format(L10N.getString("err.class_not_assignable"), loadedClass.getName(), name);
                    throw new ServletException(message);
                }
                listenerClass = (Class<T>) loadedClass;
            }
            return listenerClass.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            throw (ServletException) new ServletException().initCause(e);
        } catch (InstantiationException e) {
            throw (ServletException) new ServletException().initCause(e);
        } catch (IllegalAccessException e) {
            throw (ServletException) new ServletException().initCause(e);
        } catch (NoSuchMethodException | InvocationTargetException e) {
            throw (ServletException) new ServletException().initCause(e);
        }
    }

    public JspConfigDescriptor getJspConfigDescriptor() {
        return jspConfig;
    }

    @Override public ClassLoader getClassLoader() {
        return contextClassLoader;
    }

    @Override public void declareRoles(String... roleNames) {
        if (roleNames != null) {
            for (int i = 0; i < roleNames.length; i++) {
                SecurityRole role = new SecurityRole();
                role.roleName = roleNames[i];
                securityRoles.add(role);
            }
        }
    }

    // -- 4.0 --

    @Override public void setRequestCharacterEncoding(String s) {
        requestCharacterEncoding = s;
    }

    @Override public String getRequestCharacterEncoding() {
        return requestCharacterEncoding;
    }

    @Override public void setResponseCharacterEncoding(String s) {
        responseCharacterEncoding = s;
    }

    @Override public String getResponseCharacterEncoding() {
        return responseCharacterEncoding;
    }

    @Override public void setSessionTimeout(int timeout) {
        sessionTimeout = timeout;
    }

    @Override public int getSessionTimeout() {
        return sessionTimeout;
    }

    // -- SessionContext interface implementation --

    @Override
    public boolean isDistributable() {
        return distributable;
    }

    @Override
    public byte[] getContextDigest() {
        return digest;
    }

    @Override
    public Collection<HttpSessionAttributeListener> getSessionAttributeListeners() {
        return sessionAttributeListeners;
    }

    @Override
    public Collection<HttpSessionIdListener> getSessionIdListeners() {
        return sessionIdListeners;
    }

    @Override
    public Collection<HttpSessionListener> getSessionListeners() {
        return sessionListeners;
    }

    @Override
    public Collection<HttpSessionActivationListener> getSessionActivationListeners() {
        return sessionActivationListeners;
    }

    @Override public String getVirtualServerName() {
        // TODO: Virtual host support -- requires host-to-context routing
        // in the HTTP listener and a virtual server name registry
        throw new UnsupportedOperationException();
    }

    /**
     * Parses a JSP file and returns a compiled Servlet instance.
     * 
     * <p>This method uses in-memory compilation for better performance,
     * eliminating the need for temporary files on disk. It also tracks
     * dependencies to enable incremental compilation.</p>
     * 
     * @param path the resource path to the JSP file in the context
     * @return a compiled Servlet instance
     * @throws RuntimeException if parsing, compilation, or loading fails
     */
    public Servlet parseJSPFile(String path) {
        try {
            // Step 1: Initialize JSP infrastructure if needed
            initializeJSPInfrastructure();
            
            // Step 2: Get InputStream for the JSP file
            InputStream jspInputStream = getResourceAsStream(path);
            if (jspInputStream == null) {
                throw new IllegalArgumentException("JSP file not found: " + path);
            }

            // Step 3: Resolve comprehensive JSP properties from configuration
            JspPropertyGroupResolver.ResolvedJSPProperties jspProperties = 
                JspPropertyGroupResolver.resolve(path, jspConfig);
            String encoding = jspProperties.getPageEncoding();

            // Step 4: Parse JSP file using parser factory with resolved properties
            JspPage jspPage;
            try {
                jspPage = jspParserFactory.parseJSP(jspInputStream, encoding, path, jspProperties);
            } catch (JspParseException e) {
                throw new RuntimeException("Failed to parse JSP file: " + path, e);
            } finally {
                try {
                    jspInputStream.close();
                } catch (IOException e) {
                    // Log but don't fail
                    events().warn("warn.jsp_input_stream_close_failed").attr("path", path).emit();
                }
            }

            // Step 5: Create taglib registry and generate Java source code in memory
            TaglibRegistry taglibRegistry = new TaglibRegistry(this);
            String className = generateClassNameFromPath(path);
            
            ByteArrayOutputStream sourceOut = new ByteArrayOutputStream();
            JspCodeGenerator generator = new JspCodeGenerator(jspPage, sourceOut, taglibRegistry, jspProperties);
            generator.setClassName(className);
            generator.generateCode();
            String sourceCode = sourceOut.toString("UTF-8");

            // Step 6: Compile Java source in memory (no temp files)
            InMemoryJavaCompiler.CompilationResult result = jspCompiler.compile(className, sourceCode);
            
            if (!result.isSuccess()) {
                // Build detailed error message
                StringBuilder errorMsg = new StringBuilder();
                errorMsg.append("Failed to compile JSP: ").append(path).append("\n");
                for (InMemoryJavaCompiler.CompilationError error : result.getErrors()) {
                    errorMsg.append("  Line ").append(error.getJavaLine());
                    errorMsg.append(": ").append(error.getMessage()).append("\n");
                }
                throw new RuntimeException(errorMsg.toString());
            }

            // Step 7: Get compiled class directly from result
            Class<?> servletClass = result.getCompiledClass();

            // Step 8: Create instance and cast to Servlet
            Object instance = servletClass.getDeclaredConstructor().newInstance();
            if (!(instance instanceof Servlet)) {
                throw new RuntimeException("Generated class is not a Servlet: " + className);
            }
            
            // Step 9: Record compilation for dependency tracking
            Set<String> dependencies = extractDependencies(jspPage);
            jspDependencyTracker.recordCompilation(path, dependencies);
            
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine(MessageFormat.format(L10N.getString("info.jsp_compiled"), path, className));
            }

            return (Servlet) instance;

        } catch (IOException e) {
            throw new RuntimeException("I/O error during JSP processing: " + path, e);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed to instantiate JSP servlet: " + path, e);
        }
    }
    
    /**
     * Initializes JSP infrastructure components if not already initialized.
     */
    private synchronized void initializeJSPInfrastructure() {
        if (jspParserFactory == null) {
            jspParserFactory = new JspParserFactory();
        }
        
        if (jspCompiler == null) {
            ClassLoader parentLoader = contextClassLoader != null ? contextClassLoader : getClass().getClassLoader();
            jspCompiler = new InMemoryJavaCompiler(parentLoader);
            
            // Build compilation classpath from dependency jars (servlet API, JSP API, etc.)
            ClassLoader cl = parentLoader.getParent();
            if (cl instanceof DependencyClassLoader) {
                try {
                    jspCompiler.setClasspath(((DependencyClassLoader) cl).getClasspathFiles());
                } catch (IOException e) {
                    events().warn("warn.jsp_compilation_classpath_failed").thrown(e).emit();
                }
            }
        }
        
        if (jspDependencyTracker == null) {
            jspDependencyTracker = new JspDependencyTracker(this, root);
        }
    }
    
    /**
     * Extracts dependencies from a parsed JSP page.
     * 
     * @param jspPage the parsed JSP page
     * @return set of included file paths
     */
    private Set<String> extractDependencies(JspPage jspPage) {
        Set<String> dependencies = new HashSet<String>();
        
        // Add static includes
        List<String> includes = jspPage.getIncludes();
        if (includes != null) {
            dependencies.addAll(includes);
        }
        
        // Add taglib TLD references
        // Note: JspPage would need to track these - simplified for now
        
        return dependencies;
    }
    
    /**
     * Checks if a JSP file needs recompilation.
     * 
     * @param path the JSP file path
     * @return true if the JSP needs recompilation
     */
    public boolean jspNeedsRecompilation(String path) {
        if (jspDependencyTracker == null) {
            return true; // Not yet initialized, assume needs compilation
        }
        return jspDependencyTracker.needsRecompilation(path);
    }
    
    /**
     * Invalidates a JSP file and any files that depend on it.
     * Called when a file is modified (e.g., by hot deployment).
     * 
     * @param path the path that was modified
     * @return set of JSP files that need recompilation
     */
    public Set<String> invalidateJSP(String path) {
        if (jspDependencyTracker == null) {
            return new HashSet<String>();
        }
        return jspDependencyTracker.invalidate(path);
    }

    /**
     * Generates a valid Java class name from a JSP file path.
     */
    private String generateClassNameFromPath(String path) {
        // Remove leading slash and file extension
        String name = path.startsWith("/") ? path.substring(1) : path;
        int dotIndex = name.lastIndexOf('.');
        if (dotIndex > 0) {
            name = name.substring(0, dotIndex);
        }

        // Replace invalid characters with underscores
        StringBuilder className = new StringBuilder();
        boolean capitalizeNext = true;
        
        for (char c : name.toCharArray()) {
            if (Character.isJavaIdentifierPart(c)) {
                className.append(capitalizeNext ? Character.toUpperCase(c) : c);
                capitalizeNext = false;
            } else {
                className.append('_');
                capitalizeNext = true;
            }
        }

        // Ensure it starts with a valid character
        String result = className.toString();
        if (result.isEmpty() || !Character.isJavaIdentifierStart(result.charAt(0))) {
            result = "JSP_" + result;
        }

        return result + "_jsp";
    }

    @Override public ServletRegistration.Dynamic addJspFile(String servletName, String jspFile) {
        if (initialized) {
            throw new IllegalStateException();
        }
        if (servletName == null || servletName.length() == 0) {
            throw new IllegalArgumentException();
        }
        Servlet servlet = parseJSPFile(jspFile);
        ServletDef servletDef = new ServletDef();
        servletDef.name = servletName;
        servletDef.className = servlet.getClass().getName();
        addServletDef(servletDef);
        return servletDef;
    }

}
