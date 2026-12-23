package io.papermc.paper;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.papermc.paper.registry.PaperRegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import javax.management.ObjectName;
import joptsimple.OptionSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.Main;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.RollingRandomAccessFileAppender;

/**
 * Запасной процесс сервера (loqqin). Включается только свойством {@code paper.spareProcess.dir}, без него класс не загружается.
 * <p>
 * Процесс заранее готовит JVM, реестры и прогревает загрузку датапаков, затем ждёт строку {@code go <pid лаунчера>} в stdin. До неё он не трогает
 * порт, миры, плагины, БД, конфиги и логи: в это время рядом работает настоящий сервер. Любой сбой до команды завершает процесс.
 * Ограничение: bootstrapper плагина срабатывает уже после заморозки встроенных реестров, менять их через registry events нельзя.
 */
public final class SpareProcess {

    private SpareProcess() {
    }

    public static void prepareAndWait(final OptionSet options) {
        try {
            final Path dir = Path.of(System.getProperty("paper.spareProcess.dir"));
            Bootstrap.bootStrap();
            Bootstrap.validate();
            ca.spottedleaf.dataconverter.minecraft.datatypes.MCTypeRegistry.init();
            DataFixers.getDataFixer();
            dryLoad(options, dir);
            releaseHeap();

            final String pid = Long.toString(ProcessHandle.current().pid());
            final Path temp = Files.writeString(dir.resolve("waiting.tmp"), pid);
            Files.move(temp, dir.resolve("waiting"), StandardCopyOption.ATOMIC_MOVE);

            final String command = readLine();
            if (command == null || !command.startsWith("go ")) {
                throw new IllegalStateException("Неизвестная команда запасному процессу: " + command);
            }
            org.bukkit.craftbukkit.Main.BOOT_TIME = Instant.now();
            stopWithLauncher(Long.parseLong(command.substring(3).trim()));
            enableServerLog();
            Files.writeString(dir.resolve("started"), pid);
        } catch (final Throwable throwable) {
            // Дальше идти нельзя: сервер без команды занял бы порт и миры работающего
            throwable.printStackTrace();
            Runtime.getRuntime().halt(1);
        }
    }

    /**
     * Отдаёт системе мусор подготовки (больше гигабайта): при большом -Xms сборок за это время не бывает. Лаунчер задаёт маленький MinHeapSize, поэтому
     * первая сборка ужимает кучу до живых объектов, а вторая расширяет её обратно до прежнего размера уже нетронутыми страницами.
     */
    private static void releaseHeap() throws Exception {
        final HotSpotDiagnosticMXBean vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        final Runtime runtime = Runtime.getRuntime();
        final long initialHeap = runtime.totalMemory();
        fullGc();
        if (runtime.totalMemory() >= initialHeap) {
            return;
        }
        Thread.sleep(1000L); // G1 возвращает страницы в фоне, а ещё не возвращённые при расширении взял бы обратно вместе с мусором
        final long used = runtime.totalMemory() - runtime.freeMemory();
        final String minFreeRatio = vm.getVMOption("MinHeapFreeRatio").getValue();
        // 100 остаётся до конца: с маленьким MinHeapSize работающий сервер иначе ужимал бы кучу ниже -Xms
        vm.setVMOption("MaxHeapFreeRatio", "100");
        // Доля задаётся целыми процентами, округляем в меньшую сторону: недостающее куча доберёт сама, а лишние гигабайты изменили бы работу G1
        vm.setVMOption("MinHeapFreeRatio", Long.toString(Math.max(40L, 98L - used * 100L / initialHeap)));
        fullGc();
        vm.setVMOption("MinHeapFreeRatio", minFreeRatio);
        System.out.println("Spare process heap: " + (used >> 20) + " MB used, " + (runtime.totalMemory() >> 20) + " MB committed");
    }

    // System.gc() отключён флагом DisableExplicitGC, а гистограмма живых объектов всегда начинается с полной сборки
    private static void fullGc() throws Exception {
        ManagementFactory.getPlatformMBeanServer().invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
            new Object[]{new String[0]}, new String[]{String[].class.getName()});
    }

    // Читаем по байту без буфера: всё после команды достанется обычной консоли сервера
    private static String readLine() throws IOException {
        final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        int next;
        while ((next = System.in.read()) != '\n') {
            if (next < 0) {
                return null;
            }
            line.write(next);
        }
        return line.toString(StandardCharsets.UTF_8);
    }

    // Процесс не дочерний для лаунчера, поэтому при его внезапной смерти штатно останавливаем сервер сами
    private static void stopWithLauncher(final long launcherPid) {
        final ProcessHandle launcher = ProcessHandle.of(launcherPid).orElseThrow(() -> new IllegalStateException("Лаунчер уже завершился"));
        launcher.onExit().thenRun(() -> new Thread(() -> System.exit(0), "Spare process launcher watcher").start());
    }

    private static void enableServerLog() throws Exception {
        final URL config = Objects.requireNonNull(SpareProcess.class.getClassLoader().getResource("log4j2.xml"));
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        context.setConfigLocation(config.toURI());
        // Политика ротации сравнивает время файла со стартом JVM, а он раньше последней записи прошлого сервера: начинаем новый файл сами
        if (context.getConfiguration().getAppender("File") instanceof final RollingRandomAccessFileAppender file && file.getManager().getFileSize() > 0) {
            file.getManager().rollover();
        }
    }

    private static void dryLoad(final OptionSet options, final Path dir) throws Exception {
        final PaperRegistryAccess access = PaperRegistryAccess.instance();
        final Set<RegistryKey<?>> before = access.getLoadedServerBackedRegistries();
        final Path world = Files.createDirectory(dir.resolve("dry-world"));
        final List<String> disabledAdvancements = org.spigotmc.SpigotConfig.disabledAdvancements;
        org.spigotmc.SpigotConfig.disabledAdvancements = List.of();
        PaperRegistryAccess.setDryLoad(true);
        try (LevelStorageSource.LevelStorageAccess level = LevelStorageSource.createDefault(world).validateAndCreateAccess("dry")) {
            final DedicatedServerSettings settings = new DedicatedServerSettings(options);
            final PackRepository packs = ServerPacksSource.createPackRepository(level);
            io.papermc.paper.datapack.DynamicBuiltinPacks.refreshAllMetadata(level);
            final WorldLoader.InitConfig config = Main.loadOrCreateConfig(settings.getProperties(), null, false, packs);
            Util.<WorldStem>blockUntilDone(executor -> WorldLoader.load(config, context -> {
                final Registry<LevelStem> dimensions = context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM);
                return Main.createNewWorldData(settings, context, dimensions, false, false);
            }, WorldStem::new, Util.backgroundExecutor(), executor)).get().close();
        } finally {
            PaperRegistryAccess.setDryLoad(false);
            org.spigotmc.SpigotConfig.disabledAdvancements = disabledAdvancements;
        }
        if (!access.getLoadedServerBackedRegistries().equals(before)) {
            throw new IllegalStateException("Пробная загрузка датапаков изменила реестры Bukkit");
        }
        try (Stream<Path> files = Files.walk(world)) {
            for (final Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
