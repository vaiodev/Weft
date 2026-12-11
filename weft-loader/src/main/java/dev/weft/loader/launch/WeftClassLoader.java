package dev.weft.loader.launch;

import dev.weft.loader.WeftException;
import dev.weft.loader.access.AccessWidener;
import dev.weft.loader.fabric.FabricEnvironment;
import dev.weft.loader.fabric.FabricLaunch;
import dev.weft.loader.mod.ModMetadata;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.SecureClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

public final class WeftClassLoader extends SecureClassLoader implements Closeable {
    static {
        registerAsParallelCapable();
    }

    private static final List<String> PARENT_PREFIXES = List.of(
            "java.", "jdk.", "sun.", "dev.weft.loader.", "org.spongepowered.", "org.objectweb.asm.",
            "net.fabricmc.api.", "net.fabricmc.loader.");
    private static final Set<String> BOOTSTRAP_CONTRACTS = Set.of(
            "dev.weft.api.ModInitializer", "dev.weft.api.ClientModInitializer", "dev.weft.api.DedicatedServerModInitializer");
    private static final ClassLoader PLATFORM = ClassLoader.getPlatformClassLoader();
    private static final Set<String> PLATFORM_PACKAGES = ModuleLayer.boot().modules().stream()
            .filter(module -> module.getClassLoader() == null || module.getClassLoader() == PLATFORM)
            .flatMap(module -> module.getPackages().stream())
            .collect(Collectors.toUnmodifiableSet());
    private static final URLStreamHandler JAR_RESOURCES = new URLStreamHandler() {
        @Override
        protected URLConnection openConnection(URL url) throws IOException {
            // Use a normal JarURLConnection without adding this JAR to the JVM-wide open-file cache.
            URLConnection connection = URI.create(url.toExternalForm()).toURL().openConnection();
            connection.setUseCaches(false);
            return connection;
        }
    };

    private final List<Source> sources;
    private final SourceIndex index;
    private final Set<String> invalidClasses = ConcurrentHashMap.newKeySet();
    private volatile Entrypoints entrypoints;
    private FabricLaunch fabric;
    private volatile IMixinTransformer transformer;
    private volatile AccessWidener accessWidener = new AccessWidener();
    private volatile LaunchSide side;

    public WeftClassLoader(ClassLoader parent, List<Path> classpath) throws IOException {
        super("Weft", Objects.requireNonNull(parent));
        var opened = new ArrayList<Source>();
        try {
            for (Path path : new LinkedHashSet<>(classpath)) {
                opened.add(new Source(path, opened.size()));
            }
        } catch (IOException | RuntimeException e) {
            closeSources(opened, e);
            throw e;
        }
        sources = List.copyOf(opened);
        index = new SourceIndex(sources);
    }

    synchronized void initialize(LaunchSide side, List<ModMetadata> mods, Path gameDir, AccessWidener widener,
                                 FabricLaunch fabric, boolean dataGeneration, StartupReport startup) throws IOException {
        if (entrypoints != null) {
            throw new WeftException("This Weft class loader has already been initialized");
        }
        this.fabric = fabric;
        FabricLoaderImpl.INSTANCE.bind(fabric);
        this.side = side;
        accessWidener = widener;
        entrypoints = new Entrypoints(side, mods, gameDir, fabric, dataGeneration, startup);
        transformer = WeftMixins.initialize(this, side, mods);
    }

    Entrypoints entrypoints() {
        var entry = entrypoints;
        if (entry == null) {
            throw new WeftException("A bootstrap hook ran before Weft initialization");
        }
        return entry;
    }

    private static boolean isParentOwned(String binaryName) {
        return BOOTSTRAP_CONTRACTS.contains(binaryName) || PARENT_PREFIXES.stream().anyMatch(binaryName::startsWith);
    }

    private static String packageName(String binaryName) {
        int dot = binaryName.lastIndexOf('.');
        return dot < 0 ? "" : binaryName.substring(0, dot);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            if (invalidClasses.contains(name)) {
                throw new ClassNotFoundException("Cannot load a Mixin implementation as a class: " + name);
            }
            Class<?> type = findLoadedClass(name);
            if (type == null) {
                if (isParentOwned(name)) {
                    type = getParent().loadClass(name);
                } else if (PLATFORM_PACKAGES.contains(packageName(name))) {
                    type = PLATFORM.loadClass(name);
                } else {
                    // No AppClassLoader fallback: a game class must never escape transformation.
                    type = findClass(name);
                }
            }
            if (resolve) {
                resolveClass(type);
            }
            return type;
        }
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        String entryName = name.replace('.', '/') + ".class";
        if (!validResourceName(entryName)) {
            throw new ClassNotFoundException(name);
        }
        var mixin = transformer;
        try {
            ClassData data = readLocalClass(entryName);
            if (data != null) {
                byte[] widened = prepare(name, entryName, data.bytes());
                byte[] bytes = mixin == null ? widened : mixin.transformClassBytes(name, name, widened);
                defineOrCheckPackage(name, data.location(), data.manifest());
                // JarFile verifies the original entries. Defined classes are not publisher-signed:
                // Mixin can change their bytes or generate unsigned classes in the same package.
                return defineClass(name, bytes, 0, bytes.length, new CodeSource(data.location(), (CodeSigner[]) null));
            }
            if (mixin != null && mixin.getExtensions().getSyntheticClassRegistry().findSyntheticClass(name) != null) {
                byte[] generated = mixin.transformClassBytes(name, name, null);
                if (generated != null) {
                    return defineClass(name, generated, 0, generated.length);
                }
            }
        } catch (IOException e) {
            throw new ClassNotFoundException("Cannot read " + name, e);
        }
        throw new ClassNotFoundException(name);
    }

    // Mixin inspects the same bytes loadClass would see, without defining classes or re-entering Mixin.
    byte[] readClassBytes(String name) throws IOException, ClassNotFoundException {
        String entryName = name.replace('.', '/') + ".class";
        if (validResourceName(entryName)) {
            ClassLoader owner = resourceOwner(entryName, getParent());
            if (owner != null) {
                try (var in = owner.getResourceAsStream(entryName)) {
                    if (in != null) {
                        return in.readAllBytes();
                    }
                }
            } else {
                ClassData data = readLocalClass(entryName);
                if (data != null) {
                    return prepare(name, entryName, data.bytes());
                }
            }
        }
        throw new ClassNotFoundException(name);
    }

    private byte[] prepare(String name, String entryName, byte[] bytes) throws ClassNotFoundException {
        bytes = FabricEnvironment.strip(name, bytes, side);
        var widener = accessWidener;
        return widener.isEmpty() ? bytes : widener.apply(entryName.substring(0, entryName.length() - 6), bytes);
    }

    private ClassData readLocalClass(String entryName) throws IOException {
        for (Source source : index.candidates(entryName)) {
            try {
                ClassData data = source.readClass(entryName);
                if (data != null) {
                    return data;
                }
            } catch (IOException e) {
                throw new IOException("Cannot read " + entryName + " from " + source.path, e);
            }
        }
        return null;
    }

    URL[] classpathUrls() {
        return sources.stream().map(source -> source.location).toArray(URL[]::new);
    }

    boolean isClassLoaded(String name) {
        return findLoadedClass(name) != null;
    }

    void registerInvalidClass(String name) {
        invalidClasses.add(name);
    }

    URL findConfig(List<Path> roots, String name) {
        if (validResourceName(name)) {
            for (Path root : roots) {
                for (Source source : sources) {
                    if (source.path.equals(root) && source.hasFile(name)) {
                        return source.resource(name);
                    }
                }
            }
        }
        return null;
    }

    // Parallel loading can define different classes from the same package at the same time.
    private synchronized void defineOrCheckPackage(String name, URL location, Manifest manifest) {
        String pkg = packageName(name);
        if (pkg.isEmpty()) {
            return;
        }
        Attributes section = manifest == null ? null : manifest.getAttributes(pkg.replace('.', '/') + "/");
        Attributes main = manifest == null ? null : manifest.getMainAttributes();
        boolean sealed = "true".equalsIgnoreCase(attribute(section, main, Attributes.Name.SEALED));
        Package defined = getDefinedPackage(pkg);
        if (defined != null) {
            if (defined.isSealed() ? !defined.isSealed(location) : sealed) {
                throw new SecurityException("Sealing violation for package " + pkg + " from " + location);
            }
            return;
        }
        definePackage(pkg,
                attribute(section, main, Attributes.Name.SPECIFICATION_TITLE),
                attribute(section, main, Attributes.Name.SPECIFICATION_VERSION),
                attribute(section, main, Attributes.Name.SPECIFICATION_VENDOR),
                attribute(section, main, Attributes.Name.IMPLEMENTATION_TITLE),
                attribute(section, main, Attributes.Name.IMPLEMENTATION_VERSION),
                attribute(section, main, Attributes.Name.IMPLEMENTATION_VENDOR), sealed ? location : null);
    }

    private static String attribute(Attributes section, Attributes main, Attributes.Name name) {
        String value = section == null ? null : section.getValue(name);
        return value != null || main == null ? value : main.getValue(name);
    }

    private static ClassLoader resourceOwner(String name, ClassLoader parent) {
        String dotted = name.replace('/', '.');
        if (isParentOwned(dotted)) {
            return parent;
        }
        if (dotted.endsWith(".class") && PLATFORM_PACKAGES.contains(packageName(dotted.substring(0, dotted.length() - 6)))) {
            return PLATFORM;
        }
        return null;
    }

    @Override
    public URL getResource(String name) {
        if (!validResourceName(name)) {
            return null;
        }
        ClassLoader owner = resourceOwner(name, getParent());
        if (owner != null) {
            return owner.getResource(name);
        }
        URL local = findResource(name);
        return local != null ? local : getParent().getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        if (!validResourceName(name)) {
            return Collections.emptyEnumeration();
        }
        ClassLoader owner = resourceOwner(name, getParent());
        if (owner != null) {
            return owner.getResources(name);
        }
        var urls = new LinkedHashMap<String, URL>();
        findResources(name).asIterator().forEachRemaining(url -> urls.putIfAbsent(url.toExternalForm(), url));
        getParent().getResources(name).asIterator().forEachRemaining(url -> urls.putIfAbsent(url.toExternalForm(), url));
        return Collections.enumeration(urls.values());
    }

    @Override
    protected URL findResource(String name) {
        for (Source source : index.candidates(name)) {
            URL url = source.resource(name);
            if (url != null) {
                return url;
            }
        }
        return null;
    }

    @Override
    protected Enumeration<URL> findResources(String name) {
        var urls = new ArrayList<URL>();
        for (Source source : index.candidates(name)) {
            URL url = source.resource(name);
            if (url != null) {
                urls.add(url);
            }
        }
        return Collections.enumeration(urls);
    }

    private static boolean validResourceName(String name) {
        return !name.startsWith("/") && name.indexOf('\\') < 0 && name.indexOf(':') < 0 && name.indexOf('\0') < 0
                && !name.equals("..") && !name.startsWith("../") && !name.endsWith("/..") && !name.contains("/../");
    }

    @Override
    public synchronized void close() throws IOException {
        var failure = new IOException("Could not close the Weft classpath");
        if (fabric != null) {
            try {
                fabric.close();
            } catch (IOException e) {
                failure.addSuppressed(e);
            }
        }
        closeSources(sources, failure);
        if (failure.getSuppressed().length != 0) {
            throw failure;
        }
    }

    private static void closeSources(List<Source> sources, Throwable failure) {
        for (Source source : sources) {
            try {
                source.close();
            } catch (IOException e) {
                failure.addSuppressed(e);
            }
        }
    }

    private record ClassData(byte[] bytes, URL location, Manifest manifest) {}

    /**
     * Maps each directory inside the classpath archives to the archives that contain files there, so a
     * lookup reads only the archives that can hold the name instead of every archive on the classpath.
     * Directory sources (development outputs) can change while the game runs and are always searched.
     * Candidates keep classpath order, so the first match is the same as with a linear search.
     */
    private static final class SourceIndex {
        private static final Source[] NONE = new Source[0];

        private final List<Source> all;
        private final List<Source> directories;
        private final java.util.Map<String, Source[]> archives;

        private SourceIndex(List<Source> sources) {
            all = sources;
            directories = sources.stream().filter(source -> source.jar == null).toList();
            var building = new java.util.HashMap<String, List<Source>>();
            for (Source source : sources) {
                if (source.jar == null) {
                    continue;
                }
                source.jar.versionedStream().filter(entry -> !entry.isDirectory()).forEach(entry -> {
                    List<Source> owners = building.computeIfAbsent(directoryOf(entry.getName()), ignored -> new ArrayList<>(1));
                    if (owners.isEmpty() || owners.getLast() != source) {
                        owners.add(source);
                    }
                });
            }
            var frozen = new java.util.HashMap<String, Source[]>(building.size() * 4 / 3 + 1);
            building.forEach((directory, owners) -> frozen.put(directory, owners.toArray(NONE)));
            archives = frozen;
        }

        private static String directoryOf(String name) {
            int slash = name.lastIndexOf('/');
            return slash < 0 ? "" : name.substring(0, slash);
        }

        List<Source> candidates(String name) {
            if (name.isEmpty() || name.endsWith("/")) {
                return all; // Directory lookups are rare; keep their exact JarFile semantics.
            }
            Source[] packed = archives.getOrDefault(directoryOf(name), NONE);
            if (directories.isEmpty()) {
                return java.util.Arrays.asList(packed);
            }
            var merged = new ArrayList<Source>(packed.length + directories.size());
            int a = 0;
            int d = 0;
            while (a < packed.length || d < directories.size()) {
                if (d == directories.size() || a < packed.length && packed[a].order < directories.get(d).order) {
                    merged.add(packed[a++]);
                } else {
                    merged.add(directories.get(d++));
                }
            }
            return merged;
        }
    }

    private static final class Source implements Closeable {
        private final Path path;
        private final int order;
        private final URL location;
        private final JarFile jar;

        private Source(Path path, int order) throws IOException {
            this.path = path;
            this.order = order;
            this.location = path.toUri().toURL();
            try {
                this.jar = Files.isDirectory(path) ? null : new JarFile(path.toFile(), true, ZipFile.OPEN_READ, Runtime.version());
            } catch (IOException e) {
                throw new IOException("Cannot open classpath archive " + path, e);
            }
        }

        private ClassData readClass(String name) throws IOException {
            if (jar == null) {
                Path file = path.resolve(name);
                return Files.isRegularFile(file) ? new ClassData(Files.readAllBytes(file), location, null) : null;
            }
            var entry = jar.getJarEntry(name);
            if (entry == null || entry.isDirectory()) {
                return null;
            }
            try (var in = jar.getInputStream(entry)) {
                byte[] bytes = in.readAllBytes(); // Fully reading a signed entry triggers JarFile's verification.
                return new ClassData(bytes, location, jar.getManifest());
            }
        }

        private boolean hasFile(String name) {
            if (jar == null) {
                return Files.isRegularFile(path.resolve(name));
            }
            var entry = jar.getJarEntry(name);
            return entry != null && !entry.isDirectory();
        }

        private URL resource(String name) {
            try {
                if (jar == null) {
                    Path file = path.resolve(name);
                    return Files.exists(file) ? file.toUri().toURL() : null;
                }
                var entry = jar.getJarEntry(name);
                if (entry == null) {
                    return null;
                }
                String encoded = new URI(null, null, "/" + entry.getRealName(), null).toASCIIString();
                URI resource = URI.create("jar:" + location.toExternalForm().replace("!", "%21") + "!" + encoded);
                return URL.of(resource, JAR_RESOURCES);
            } catch (IOException | URISyntaxException e) {
                throw new IllegalStateException("Cannot create a resource URL for " + name + " in " + path, e);
            }
        }

        @Override
        public void close() throws IOException {
            if (jar != null) {
                jar.close();
            }
        }
    }
}
