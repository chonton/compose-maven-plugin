package org.honton.chas.compose.maven.plugin;

import com.sun.security.auth.module.UnixSystem;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.lang.ProcessBuilder.Redirect;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.apache.maven.settings.Settings;
import org.codehaus.plexus.interpolation.InterpolationException;
import org.codehaus.plexus.interpolation.Interpolator;

/** Turn on compose application */
@Mojo(name = "up", defaultPhase = LifecyclePhase.PRE_INTEGRATION_TEST, threadSafe = true)
public class ComposeUp extends ComposeLogsGoal {

  private final Interpolator interpolator;
  private final MavenProject mavenProject;
  private final Properties workingSet;

  /** Environment variables to apply */
  @Parameter Map<String, String> env = new HashMap<>();

  /**
   * Map&lt;String,String> of port property interpolations. After port properties are assigned with
   * host port values, each entry is interpolated and added to portPropertiesFile
   */
  @Parameter Map<String, String> portProperties;

  /**
   * Map&lt;String,String> of project properties to export. After port properties are assigned with
   * host port values, each entry is interpolated and added to Maven project properties
   */
  @Parameter Map<String, String> projectProperties;

  /** Number of seconds to wait for pulling images */
  @Parameter(property = "compose.pullTimeout", defaultValue = "180")
  int pullTimeout;

  /**
   * Add port assignments to specified properties file. File name is resolved relative to
   * target/compose. Set failsafe.systemPropertiesFile to same location.
   */
  @Parameter(
      property = "compose.portPropertiesFile",
      defaultValue = "ports.properties",
      required = true)
  String portPropertiesFile;

  private Path portPropertiesPath;
  private List<PortInfo> portInfos;

  @Inject
  public ComposeUp(MavenSession mavenSession, MavenProject mavenProject, Settings settings) {
    workingSet = new Properties();
    interpolator =
        InterpolatorFactory.createInterpolator(mavenProject, mavenSession, settings, workingSet);
    this.mavenProject = mavenProject;
  }

  private static boolean isPort(String portStr) {
    try {
      int port = Integer.parseInt(portStr);
      return port > 1024;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  @Override
  void doCommands() throws IOException, MojoExecutionException {
    if (!readCompose()) {
      getLog().info("No linked compose file, `compose up` not executed");
      return;
    }

    Path portsFile = composeProject.resolve(PORTS_YAML);
    portInfos = readPorts(portsFile);

    loadPortProperties();

    createHostSourceDirs();
    allocatePorts();
    boolean hasEnv = createEnvFile();

    // pull images
    pullImages(hasEnv);

    long deadLine = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeout);
    startContainers(hasEnv, deadLine);

    // if success, assign maven variables
    assignMavenVariables(deadLine, new ArrayList<>(portInfos));

    if (portProperties != null) {
      interpolateAliases("port", portProperties, workingSet);
    }
    if (projectProperties != null) {
      interpolateAliases("project", projectProperties, mavenProject.getProperties());
    }
    try (BufferedWriter writer = Files.newBufferedWriter(portPropertiesPath)) {
      workingSet.store(writer, "updated by compose-maven-plugin");
    }
  }

  private List<PortInfo> readPorts(Path portsFile) throws IOException {
    if (!Files.isReadable(portsFile)) {
      return List.of();
    }
    List<Map<String, String>> ports = readYamlFile(portsFile);
    return ports.stream().map(PortInfo::fromMap).toList();
  }

  private void pullImages(boolean hasEnv) throws MojoExecutionException {
    final CommandBuilder pullBuilder =
        createBuilder("up").addOption("--quiet-pull").addOption("--no-start");
    if (hasEnv) {
      pullBuilder.addGlobalOption("--env-file", DOT_ENV);
    }
    executeComposeCommand(pullBuilder, pullTimeout);
  }

  private void startContainers(boolean hasEnv, long deadLine)
      throws IOException, MojoExecutionException {
    Process process = startEventsWatcher();
    try {
      composeUp(hasEnv, deadLine);
      trackWatchProcess(process);
    } catch (IOException | MojoExecutionException e) {
      process.destroy();
      throw e;
    }
  }

  private Process startEventsWatcher() throws IOException {
    Path logPath = createLogDir().resolve("events.jsonp");

    CommandBuilder builder = createBuilder("events").addOption("--json");
    List<String> command = builder.getCommand();
    ProcessBuilder processBuilder = new ProcessBuilder(command);
    Path cwd = builder.getCwd();
    processBuilder.directory(cwd.toFile());
    processBuilder.redirectError(Redirect.INHERIT);
    processBuilder.redirectOutput(logPath.toFile());

    Process process = processBuilder.start();
    process.getOutputStream().close();
    return process;
  }

  private void composeUp(boolean hasEnv, long deadLine) throws IOException, MojoExecutionException {
    // start containers
    final CommandBuilder builder =
        createBuilder("up")
            .addOption("--detach")
            .addOption("--renew-anon-volumes")
            .addOption("--remove-orphans")
            .addOption("--wait");
    if (hasEnv) {
      builder.addGlobalOption("--env-file", DOT_ENV);
    }

    try {
      ExecHelper execHelper = new ExecHelper();
      execHelper.createProcess(getLog(), builder, null);
      execHelper.waitForExit(deadLine);
    } catch (MojoExecutionException e) {
      // if compose up failed, save logs
      saveServiceLogs();
      throw e;
    }
  }

  private void loadPortProperties() throws IOException {
    portPropertiesPath = composeProject.resolve(portPropertiesFile);
    if (Files.exists(portPropertiesPath)) {
      try (BufferedReader reader = Files.newBufferedReader(portPropertiesPath)) {
        workingSet.load(reader);
      }
    }
  }

  private Map<String, String> getUnixEnv() {
    Map<String, String> unixEnv = new HashMap<>();
    try {
      final UnixSystem system = new UnixSystem();
      unixEnv.put("UID", Long.toString(system.getUid()));
      unixEnv.put("GID", Long.toString(system.getGid()));
    } catch (RuntimeException e) {
      getLog().debug("Failed to retrieve unix system properties", e);
    }
    return unixEnv;
  }

  private void allocatePorts() throws IOException {
    for (PortInfo portInfo : portInfos) {
      String envVar = portInfo.getEnv();
      if (envVar != null) {
        String key = portInfo.getProperty();
        try {
          String value = interpolator.interpolate(key);
          if (value == null || value.equals(key)) {
            try (ServerSocket serverSocket = new ServerSocket(0)) {
              value = Integer.toString(serverSocket.getLocalPort());
              getLog().info("Allocated port: " + value + " for environment variable: " + envVar);
            }
          }
          workingSet.setProperty(key, value);
          env.put(envVar, value);
        } catch (InterpolationException ignored) {
          getLog().info("Ignored interpolation exception for port " + key);
        }
      }
    }
  }

  private boolean createEnvFile() throws IOException {
    Map<String, String> allEnv = getUnixEnv();
    if (env != null) {
      allEnv.putAll(env);
    }
    if (allEnv.isEmpty()) {
      return false;
    }

    Path envFile = composeProject.resolve(DOT_ENV);
    try (Writer writer =
        Files.newBufferedWriter(
            envFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
      allEnv.forEach(
          (k, v) -> {
            try {
              writer.append(k).append('=').append(v).append(System.lineSeparator());
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          });
    }
    return true;
  }

  private void createHostSourceDirs() throws IOException {
    Path mountsFile = composeProject.resolve(MOUNTS_YAML);
    if (Files.isReadable(mountsFile)) {
      List<String> mounts = readYamlFile(mountsFile);
      mounts.forEach(this::createSourceDirectory);
    }
  }

  private void createSourceDirectory(String location) {
    Path path = Path.of(location);
    if (!path.isAbsolute()) {
      path = composeProject.resolve(location).normalize();
    }
    if (Files.notExists(path)) {
      try {
        Files.createDirectories(path);
      } catch (IOException e) {
        getLog().warn("Unable to create directory " + path, e);
      }
    }
  }

  private void assignMavenVariables(long deadLine, List<PortInfo> portInfos)
      throws MojoExecutionException {
    while (!portInfos.isEmpty()) {
      portInfos.removeIf(this::assignMavenVariable);
      if (System.currentTimeMillis() > deadLine) {
        throw new MojoExecutionException("time out waiting for port assignment");
      }
      try {
        Thread.sleep(5_000);
      } catch (InterruptedException e) {
        throw new MojoExecutionException("interrupted waiting for port assignment", e);
      }
    }
  }

  private boolean assignMavenVariable(PortInfo portInfo) {
    CommandBuilder builder = createBuilder("port");
    builder.addOption(portInfo.getService(), portInfo.getContainer());
    String port = new ExecHelper().outputAsString(getLog(), builder).strip();
    port = port.substring(port.lastIndexOf(':') + 1);
    getLog().info("Setting " + portInfo.getProperty() + " to " + port);
    workingSet.setProperty(portInfo.getProperty(), port);
    return isPort(port);
  }

  private void interpolateAliases(String category, Map<String, String> alias, Properties consumer) {
    category += " property ";
    for (Map.Entry<String, String> aliasEntry : alias.entrySet()) {
      String name = aliasEntry.getKey();
      try {
        String target = interpolator.interpolate(aliasEntry.getValue());
        String value = workingSet.getProperty(target);
        if (value != null) {
          getLog().info("Setting " + category + target + " to " + value);
          consumer.setProperty(name, value);
        } else {
          getLog().warn(category + name + " does not have value, " + target + " not set");
        }
      } catch (InterpolationException ignored) {
        getLog().info("Ignored interpolation exception for " + category + name);
      }
    }
  }
}
