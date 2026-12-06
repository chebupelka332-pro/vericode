package io.vericode.cli;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vericode.cli.mcp.McpStdioServer;
import io.vericode.cli.setup.HostSetupInstaller;
import io.vericode.core.VericodeEngine;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.MatrixModels.FormalizerAnswer;
import io.vericode.spi.model.MatrixModels.ScenarioVector;
import io.vericode.spi.model.PassportYamlIO;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.WiringReport;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.Callable;

@Command(
        name = "vericode",
        mixinStandardHelpOptions = true,
        version = "vericode 0.1.0",
        description = "Zero-drift intent crystallization and out-of-band verification harness.",
        subcommands = {
                VericodeCli.McpCommand.class,
                VericodeCli.SetupCommand.class,
                VericodeCli.InitCommand.class,
                VericodeCli.StatusCommand.class,
                VericodeCli.SliceCommand.class,
                VericodeCli.DiffMatrixCommand.class,
                VericodeCli.LockCommand.class,
                VericodeCli.VerifyCommand.class,
                VericodeCli.WireCheckCommand.class,
                VericodeCli.UnlockCommand.class,
                VericodeCli.HookCommand.class
        }
)
public final class VericodeCli implements Runnable {

    private static final ObjectMapper JSON = PassportYamlIO.jsonMapper();

    public static void main(String[] args) {
        System.exit(new CommandLine(new VericodeCli()).execute(args));
    }

    @Override
    public void run() {
        new CommandLine(this).usage(System.err);
    }

    static Path resolveVaultDir() {
        String explicit = System.getenv("VERICODE_VAULT_DIR");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit);
        }
        String xdg = System.getenv("XDG_DATA_HOME");
        if (xdg != null && !xdg.isBlank()) {
            return Path.of(xdg, "vericode", "vault");
        }
        return Path.of(System.getProperty("user.home"), ".local", "share", "vericode", "vault");
    }

    static VericodeEngine createEngine() {
        List<LanguageDriver> drivers = new ArrayList<>();
        ServiceLoader.load(LanguageDriver.class).forEach(drivers::add);
        return new VericodeEngine(resolveVaultDir(), drivers);
    }

    static Path workspace(Path option) {
        return (option != null ? option : Path.of("")).toAbsolutePath().normalize();
    }

    static int verifyExitCode(Map<String, VerificationReport> reports) {
        return reports.values().stream().anyMatch(r -> r.status() == VerifyStatus.FAILED) ? 1 : 0;
    }

    static int wireExitCode(WiringReport report) {
        return report.status() == VerifyStatus.FAILED ? 1 : 0;
    }

    static void printJson(Object value) throws IOException {
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }

    abstract static class WorkspaceCommand implements Callable<Integer> {
        @Option(names = "--workspace", description = "Workspace root (default: current directory)")
        Path workspace;
    }

    @Command(name = "mcp", description = "Run the stdio MCP server.")
    static final class McpCommand extends WorkspaceCommand {
        @Override
        public Integer call() throws Exception {
            PrintStream protocolOut = System.out;
            System.setOut(System.err);
            VericodeEngine engine = createEngine();
            new McpStdioServer(System.in, protocolOut, engine, workspace(workspace)).run();
            return 0;
        }
    }

    @Command(name = "setup", description = "Install Vericode into an agent host.")
    static final class SetupCommand implements Callable<Integer> {
        @Option(names = "--host", required = true, description = "claude|codex|opencode|agy|all")
        String host;
        @Option(names = "--project", description = "Project directory for project-scoped config")
        Path project;
        @Option(names = "--home", description = "Home directory (default: user.home)")
        Path home;
        @Option(names = "--bundle-dir", description = "Plugin bundle root")
        String bundleDir;

        @Override
        public Integer call() {
            HostSetupInstaller installer = new HostSetupInstaller(HostSetupInstaller.locateBundle(bundleDir));
            Path homeDir = home != null ? home : Path.of(System.getProperty("user.home"));
            Path projectDir = project != null ? project.toAbsolutePath().normalize() : null;
            installer.install(host, homeDir.toAbsolutePath().normalize(), projectDir).forEach(System.out::println);
            return 0;
        }
    }

    @Command(name = "init", description = "Initialize Vericode in a workspace.")
    static final class InitCommand extends WorkspaceCommand {
        @Option(names = "--team", description = "Team mode")
        boolean team;
        @Option(names = "--solo", description = "Solo mode (default)")
        boolean solo;

        @Override
        public Integer call() throws Exception {
            if (team && solo) {
                System.err.println("Choose either --team or --solo");
                return 2;
            }
            printJson(createEngine().initWorkspace(workspace(workspace), team ? ProjectMode.TEAM : ProjectMode.SOLO));
            return 0;
        }
    }

    @Command(name = "status", description = "Show workspace status.")
    static final class StatusCommand extends WorkspaceCommand {
        @Override
        public Integer call() throws Exception {
            printJson(createEngine().status(workspace(workspace)));
            return 0;
        }
    }

    @Command(name = "slice", description = "Print a semantic slice for a query.")
    static final class SliceCommand extends WorkspaceCommand {
        @Parameters(index = "0", description = "Query")
        String query;
        @Option(names = "--depth", defaultValue = "2")
        int depth;
        @Option(names = "--max-tokens", defaultValue = "2500")
        int maxTokens;

        @Override
        public Integer call() throws Exception {
            printJson(createEngine().slice(workspace(workspace), query, depth, maxTokens));
            return 0;
        }
    }

    @Command(name = "diff-matrix", description = "Diff two formalizer answer sets.")
    static final class DiffMatrixCommand implements Callable<Integer> {
        @Option(names = "--scenarios", required = true)
        Path scenarios;
        @Option(names = "--answers-a", required = true)
        Path answersA;
        @Option(names = "--answers-b", required = true)
        Path answersB;

        @Override
        public Integer call() throws Exception {
            List<ScenarioVector> s = JSON.readValue(Files.readString(scenarios), new TypeReference<>() { });
            List<FormalizerAnswer> a = JSON.readValue(Files.readString(answersA), new TypeReference<>() { });
            List<FormalizerAnswer> b = JSON.readValue(Files.readString(answersB), new TypeReference<>() { });
            printJson(createEngine().diffMatrix(s, a, b));
            return 0;
        }
    }

    @Command(name = "lock", description = "Validate and lock a capsule spec.")
    static final class LockCommand extends WorkspaceCommand {
        @Parameters(index = "0", description = "Capsule id")
        String capsuleId;

        @Override
        public Integer call() throws Exception {
            printJson(createEngine().lockSpec(workspace(workspace), capsuleId));
            return 0;
        }
    }

    @Command(name = "verify", description = "Verify a locked capsule (or all).")
    static final class VerifyCommand extends WorkspaceCommand {
        @Parameters(index = "0", arity = "0..1", description = "Capsule id")
        String capsuleId;
        @Option(names = "--all", description = "Verify every locked capsule")
        boolean all;

        @Override
        public Integer call() throws Exception {
            VericodeEngine engine = createEngine();
            Path root = workspace(workspace);
            if (all) {
                Map<String, VerificationReport> reports = engine.verifyAll(root);
                printJson(reports);
                return verifyExitCode(reports);
            }
            if (capsuleId == null) {
                System.err.println("Provide <capsuleId> or --all");
                return 2;
            }
            VerificationReport report = engine.verify(root, capsuleId);
            printJson(report);
            return verifyExitCode(Map.of(capsuleId, report));
        }
    }

    @Command(name = "wire-check", description = "Run wiring checks for a capsule.")
    static final class WireCheckCommand extends WorkspaceCommand {
        @Parameters(index = "0", description = "Capsule id")
        String capsuleId;

        @Override
        public Integer call() throws Exception {
            WiringReport report = createEngine().wireCheck(workspace(workspace), capsuleId);
            printJson(report);
            return wireExitCode(report);
        }
    }

    @Command(name = "unlock", description = "Human unlock of a capsule.")
    static final class UnlockCommand extends WorkspaceCommand {
        @Parameters(index = "0", description = "Capsule id")
        String capsuleId;

        @Override
        public Integer call() throws Exception {
            printJson(createEngine().unlock(workspace(workspace), capsuleId));
            return 0;
        }
    }

    @Command(name = "hook", description = "Run the host hook script.")
    static final class HookCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Event: pre-tool|on-stop|on-prompt")
        String event;
        @Option(names = "--host", description = "Host id")
        String host;
        @Option(names = "--bundle-dir", description = "Plugin bundle root")
        String bundleDir;

        @Override
        public Integer call() throws Exception {
            Path script = HostSetupInstaller.locateBundle(bundleDir).resolve("bin/vericode-hook");
            List<String> command = new ArrayList<>(List.of("python3", "-S", script.toString()));
            if (host != null) {
                command.add("--host");
                command.add(host);
            }
            command.add(event);
            return new ProcessBuilder(command).inheritIO().start().waitFor();
        }
    }
}
