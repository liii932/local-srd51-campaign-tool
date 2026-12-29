package com.dndtool.web;

import com.dndtool.service.storage.BundledCampaignRules;
import com.dndtool.service.storage.CampaignCodec;
import com.dndtool.service.storage.CampaignDomainCodec;
import com.dndtool.service.storage.CampaignStorageService;
import com.dndtool.service.storage.CampaignStorageService.InvalidRootException;
import com.dndtool.service.storage.StorageException;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;

/** Owns the SQLite campaign application and its private storage root. */
public final class StorageApplicationListener implements ServletContextListener {
    public static final String ROOT_PARAMETER = "DND_STORAGE_ROOT";
    public static final String SERVICE_ATTRIBUTE = "com.dndtool.storage.service";
    public static final String ERROR_ATTRIBUTE = "com.dndtool.storage.error";
    private static final String INVALID = "STORAGE_ROOT_INVALID";
    private static final String UNAVAILABLE = "STORAGE_UNAVAILABLE";
    private static final String IN_USE = "STORAGE_ROOT_IN_USE";
    private final String environmentRoot;
    private final String userHome;
    private Driver ownedDriver;

    public StorageApplicationListener() {
        this(System.getenv(ROOT_PARAMETER), System.getProperty("user.home"));
    }

    StorageApplicationListener(String environmentRoot, String userHome) {
        this.environmentRoot = environmentRoot;
        this.userHome = userHome;
    }

    public static CampaignStorageService service(ServletContext context) {
        Object value = context == null ? null : context.getAttribute(SERVICE_ATTRIBUTE);
        if (value instanceof CampaignStorageService service) return service;
        throw new IllegalStateException(startupError(context));
    }

    public static String startupError(ServletContext context) {
        Object value = context == null ? null : context.getAttribute(ERROR_ATTRIBUTE);
        if (INVALID.equals(value)) return INVALID;
        if (IN_USE.equals(value)) return IN_USE;
        return UNAVAILABLE;
    }

    @Override public void contextInitialized(ServletContextEvent event) {
        ServletContext context = event.getServletContext();
        try {
            Driver driver = initializeSqliteDriver(context);
            Path root;
            try {
                root = configuredRoot(context);
            } catch (IllegalArgumentException failure) {
                recordFailure(context, INVALID);
                return;
            }
            prepareRuntime(context, driver);
            context.setAttribute(SERVICE_ATTRIBUTE, new CampaignStorageService(root));
        } catch (InvalidRootException failure) {
            recordFailure(context, INVALID);
        } catch (StorageException failure) {
            recordFailure(context, "INSTANCE_LOCKED".equals(failure.code()) ? IN_USE : UNAVAILABLE);
        } catch (ClassNotFoundException | IOException | RuntimeException | LinkageError failure) {
            recordFailure(context, UNAVAILABLE);
        }
    }

    private Driver initializeSqliteDriver(ServletContext context) throws ClassNotFoundException {
        // Tomcat may have completed JDBC discovery before the WAR was visible.
        // Xerial registers its own instance during class initialization.
        Class<?> sqlite = Class.forName("org.sqlite.JDBC");
        Driver driver = DriverManager.drivers().filter(d -> d.getClass() == sqlite).findFirst().orElseThrow();
        if (sqlite.getClassLoader() == context.getClassLoader()) ownedDriver = driver;
        return driver;
    }

    private static void prepareRuntime(ServletContext context, Driver driver) {
        // Finish the independent cold loads before publishing the service or touching a campaign root.
        int workers = Math.clamp(Runtime.getRuntime().availableProcessors(), 2, 6);
        try (var loader = Executors.newFixedThreadPool(workers, Thread.ofPlatform().name("dnd-startup-", 0).factory())) {
            var sqlite = CompletableFuture.runAsync(() -> probeSqlite(driver), loader);
            var standard = CompletableFuture.supplyAsync(BundledCampaignRules::standardAvailable, loader);
            // Resolve the nested metering and command declarations in the same bounded pool.
            // Keep portable tag registration separate and leave campaign data untouched.
            var metering = CompletableFuture.runAsync(CampaignCodec.class::getDeclaredClasses, loader);
            var commands = CompletableFuture.runAsync(CampaignStorageService.class::getDeclaredClasses, loader);
            CampaignDomainCodec.prepareTypes(loader);
            metering.join();
            commands.join();
            sqlite.join();
            if (!standard.join()) context.log("Bundled standard campaign rules are unavailable.");
        }
    }

    private static void probeSqlite(Driver driver) {
        // Registration alone does not load Xerial's native library. Never probe a user database.
        try (var connection = driver.connect("jdbc:sqlite::memory:", new Properties())) {
            if (connection == null || connection.isClosed()) throw new IllegalStateException(UNAVAILABLE);
        } catch (SQLException failure) {
            throw new CompletionException(failure);
        }
    }

    private Path configuredRoot(ServletContext context) {
        String parameter = context.getInitParameter(ROOT_PARAMETER);
        String supplied = parameter == null ? environmentRoot : parameter;
        Path root = supplied == null ? absolutePath(userHome).resolve(".dndtool").resolve("campaigns")
                : absolutePath(supplied);
        String deployedRoot = context.getRealPath("/");
        if (root.getParent() == null || deployedRoot != null
                && root.startsWith(Path.of(deployedRoot).toAbsolutePath().normalize())) {
            throw new IllegalArgumentException(INVALID);
        }
        return root;
    }

    private static Path absolutePath(String value) {
        if (value == null || value.isBlank() || value.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(INVALID);
        Path path = Path.of(value);
        if (!path.isAbsolute()) throw new IllegalArgumentException(INVALID);
        return path.normalize();
    }

    private static void recordFailure(ServletContext context, String code) {
        context.setAttribute(ERROR_ATTRIBUTE, code);
        context.log("Current campaign storage failed to initialize: " + code);
    }

    @Override public void contextDestroyed(ServletContextEvent event) {
        ServletContext context = event.getServletContext();
        try {
            Object value = context.getAttribute(SERVICE_ATTRIBUTE);
            context.removeAttribute(SERVICE_ATTRIBUTE);
            if (value instanceof CampaignStorageService service) service.close();
        } catch (IOException | RuntimeException failure) {
            context.log("Current campaign storage did not close normally.");
        } finally {
            if (ownedDriver != null) {
                try { DriverManager.deregisterDriver(ownedDriver); }
                catch (SQLException | RuntimeException failure) { context.log("Could not deregister the SQLite driver."); }
                ownedDriver = null;
            }
        }
    }
}
