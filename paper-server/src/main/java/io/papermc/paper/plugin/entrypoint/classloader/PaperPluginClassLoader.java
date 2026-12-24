package io.papermc.paper.plugin.entrypoint.classloader;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.provider.entrypoint.DependencyContext;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.entrypoint.classloader.group.PaperPluginClassLoaderStorage;
import io.papermc.paper.plugin.provider.classloader.PaperClassLoaderStorage;
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup;
import io.papermc.paper.plugin.provider.configuration.PaperPluginMeta;
import org.bukkit.Bukkit;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * This is similar to a {@link org.bukkit.plugin.java.PluginClassLoader} but is completely kept hidden from the api.
 * This is only used with Paper plugins.
 *
 * @see PaperPluginClassLoaderStorage
 */
public class PaperPluginClassLoader extends PaperSimplePluginClassLoader implements ConfiguredPluginClassLoader {

    static {
        registerAsParallelCapable();
    }

    // сюда singlehotswap пишет классы после хотсвапа (build/jps-hotswap при выходе сборки build/jps)
    @Nullable
    private static final String HOTSWAP_CLASSES_DIR = System.getProperty("paper.hotswapClassesDir");

    // не время старта JVM: запасной процесс стартует задолго до загрузки плагинов
    private final long createdAt = System.currentTimeMillis();

    private final URLClassLoader libraryLoader;
    private final Set<String> seenIllegalAccess = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Logger logger;
    @Nullable
    private JavaPlugin loadedJavaPlugin;
    @Nullable
    private PluginClassLoaderGroup group;

    public PaperPluginClassLoader(Logger logger, Path source, JarFile file, PaperPluginMeta configuration, ClassLoader parentLoader, URLClassLoader libraryLoader) throws IOException {
        this(logger, source, file, configuration, parentLoader, libraryLoader, null);
    }

    public PaperPluginClassLoader(Logger logger, Path source, JarFile file, PaperPluginMeta configuration, ClassLoader parentLoader, URLClassLoader libraryLoader,
                                  URL[] urls) throws IOException {
        super(source, file, configuration, parentLoader, urls);
        this.libraryLoader = libraryLoader;

        this.logger = logger;
        if (this.configuration().hasOpenClassloader()) {
            this.group = PaperClassLoaderStorage.instance().registerOpenGroup(this);
        }
    }

    private PaperPluginMeta configuration() {
        return (PaperPluginMeta) this.configuration;
    }

    public void refreshClassloaderDependencyTree(DependencyContext dependencyContext) {
         if (this.configuration().hasOpenClassloader()) {
             return;
         }
         if (this.group != null) {
             // We need to unregister the classloader inorder to allow for dependencies
             // to be recalculated
             PaperClassLoaderStorage.instance().unregisterClassloader(this);
         }

        this.group = PaperClassLoaderStorage.instance().registerAccessBackedGroup(this, (classLoader) -> {
            return dependencyContext.isTransitiveDependency(PaperPluginClassLoader.this.configuration, classLoader.getConfiguration());
        });
    }

    // @Override
    // public URL getResource(String name) {
    //     URL resource = findResource(name);
    //     if (resource == null && this.libraryLoader != null) {
    //         return this.libraryLoader.getResource(name);
    //     }
    //     return resource;
    // }

    // @Override
    // public Enumeration<URL> getResources(String name) throws IOException {
    //     List<URL> resources = new ArrayList<>();
    //     this.addEnumeration(resources, this.findResources(name));
    //     if (this.libraryLoader != null) {
    //         addEnumeration(resources, this.libraryLoader.getResources(name));
    //     }
    //     return Collections.enumeration(resources);
    // }

    private <T> void addEnumeration(List<T> list, Enumeration<T> enumeration) {
        while (enumeration.hasMoreElements()) {
            list.add(enumeration.nextElement());
        }
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        return this.loadClass(name, resolve, true, true);
    }

    @Override
    public PluginMeta getConfiguration() {
        return this.configuration;
    }

    @Override
    public Class<?> loadClass(@NotNull String name, boolean resolve, boolean checkGroup, boolean checkLibraries) throws ClassNotFoundException {
        // System.out.println("load class " + name + " " + resolve + " " + checkGroup + " " + checkLibraries);
        try {
            Class<?> result = super.loadClass(name, resolve);
            // System.out.println("result = " + result);
            // SPIGOT-6749: Library classes will appear in the above, but we don't want to return them to other plugins
            // if (checkGroup || result.getClassLoader() == this) {
            return result;
            // }
        } catch (ClassNotFoundException ignored) {
            // System.out.println("catch notfound " + Arrays.toString(getURLs()));
        }

        if (checkLibraries) {
            try {
                final Class<?> aClass = this.libraryLoader.loadClass(name);
                System.out.println("from library = " + aClass) ;
                return aClass;
            } catch (ClassNotFoundException ignored) {
            }
        }

        if (checkGroup) {
            // This ignores the libraries of other plugins, unless they are transitive dependencies.
            if (this.group == null) {
                throw new IllegalStateException("Tried to resolve class while group was not yet initialized");
            }

            Class<?> clazz = this.group.getClassByName(name, resolve, this);
            if (clazz != null) {
                return clazz;
            }
        }

        throw new ClassNotFoundException(name);
    }

    // Хотсвап пропускает ещё не загруженные классы, поэтому при первой загрузке свежая версия берётся из папки хотсвапа, а не из jar
    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        Class<?> hotswapClass = this.findHotswapClass(name);
        return hotswapClass != null ? hotswapClass : super.findClass(name);
    }

    // без -Dpaper.hotswapClassesDir ничего не делает
    @Nullable
    private Class<?> findHotswapClass(String name) {
        if (HOTSWAP_CLASSES_DIR == null) {
            return null;
        }
        String classPath = name.replace('.', '/') + ".class";
        Path file = Path.of(HOTSWAP_CLASSES_DIR, classPath);
        // файлы старше загрузчика остались от прошлого запуска, в jar уже может быть код новее; у отсутствующего файла lastModified = 0
        if (file.toFile().lastModified() <= this.createdAt) {
            return null;
        }
        int dot = name.lastIndexOf('.');
        // только классы своего jar и новые классы в его уже загруженных пакетах, иначе чужой плагин через группу получит класс себе
        if (this.findResource(classPath) == null && (dot == -1 || this.getDefinedPackage(name.substring(0, dot)) == null)) {
            return null;
        }
        synchronized (this.getClassLoadingLock(name)) {
            Class<?> loaded = this.findLoadedClass(name);
            if (loaded != null) {
                return loaded;
            }
            try {
                byte[] bytes = Files.readAllBytes(file);
                Class<?> clazz = this.defineClass(name, bytes, 0, bytes.length, new CodeSource(this.jarUrl, (CodeSigner[]) null));
                this.logger.info("Hotswap: loaded class " + name + " from " + file);
                return clazz;
            } catch (IOException | LinkageError e) {
                this.logger.log(Level.WARNING, "Hotswap: could not load " + name + " from " + file, e);
                return null;
            }
        }
    }

    @Override
    public void init(JavaPlugin plugin) {
        PluginMeta config = this.configuration;
        PluginDescriptionFile pluginDescriptionFile = new PluginDescriptionFile(
            config.getName(),
            config.getName(),
            config.getProvidedPlugins(),
            config.getMainClass(),
            "", // Classloader load order api
            config.getPluginDependencies(), // Dependencies
            config.getPluginSoftDependencies(), // Soft Depends
            config.getLoadBeforePlugins(), // Load Before
            config.getVersion(),
            Map.of(), // Commands, we use a separate system
            config.getDescription(),
            config.getAuthors(),
            config.getContributors(),
            config.getWebsite(),
            config.getLoggerPrefix(),
            config.getLoadOrder(),
            config.getPermissions(),
            config.getPermissionDefault(),
            Set.of(), // Aware api
            config.getAPIVersion(),
            List.of() // Libraries
        );

        File dataFolder = new File(Bukkit.getPluginsFolder(), pluginDescriptionFile.getName());

        plugin.init(Bukkit.getServer(), pluginDescriptionFile, dataFolder, this.source.toFile(), this, config, this.logger);

        this.loadedJavaPlugin = plugin;
    }

    @Nullable
    @Override
    public JavaPlugin getPlugin() {
        return this.loadedJavaPlugin;
    }

    @Override
    public String toString() {
        return "PaperPluginClassLoader{" +
            "libraryLoader=" + this.libraryLoader +
            ", seenIllegalAccess=" + this.seenIllegalAccess +
            ", loadedJavaPlugin=" + this.loadedJavaPlugin +
            '}';
    }

    @Override
    public void close() throws IOException {
        try (this.jar; this.libraryLoader) {
            super.close();
        }
    }

    @Override
    public @Nullable PluginClassLoaderGroup getGroup() {
        return this.group;
    }
}
