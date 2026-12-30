package org.honton.chas.compose.maven.plugin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import org.apache.maven.plugins.annotations.Parameter;
import org.honton.chas.compose.maven.plugin.ExecHelper.Sink;
import org.honton.chas.compose.maven.plugin.yaml.ComposeConstructor;
import org.yaml.snakeyaml.Yaml;

public abstract class ComposeLogsGoal extends ComposeProjectGoal {

  protected List<PortInfo> portInfos;

  /** Directory for container logs */
  @Parameter(
      property = "compose.logs",
      defaultValue = "${project.build.directory}/compose-logs",
      required = true)
  String logs;

  private Yaml yaml;

  protected boolean readCompose() throws IOException {
    if (!Files.isReadable(composeFile)) {
      return false;
    }
    yaml = ComposeConstructor.createParser();
    Path portsFile = composeProject.resolve(PORTS_YAML);
    portInfos = Files.isReadable(portsFile) ? readPorts(portsFile) : List.of();
    return true;
  }

  <T> T readFile(Path path) throws IOException {
    try (BufferedReader reader = Files.newBufferedReader(path)) {
      return yaml.load(reader);
    }
  }

  private List<PortInfo> readPorts(Path portsPath) throws IOException {
    List<Map<String, String>> ports = readFile(portsPath);
    return ports.stream().map(PortInfo::fromMap).toList();
  }

  void saveServiceLogs() throws IOException {
    String[] allServices = getServices();
    if (allServices != null) {
      saveLogs(allServices);
    }
  }

  private String[] getServices() {
    CommandBuilder builder =
        createBuilder("ps").addOption("--format", "{{.Service}}").addOption("--all");
    String allServices = new ExecHelper().outputAsString(getLog(), builder).trim();
    return allServices.isEmpty() ? null : allServices.split("\\s+");
  }

  private void saveLogs(String[] services) throws IOException {
    Path logPath = createLogDir();

    for (String service : services) {
      CommandBuilder builder =
          createBuilder("logs").addOption("--no-log-prefix").addOption(service);
      Path output = logPath.resolve(service + ".log");

      try (Writer writer =
          Files.newBufferedWriter(
              output, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {

        Sink consumer =
            l -> {
              try {
                writer.append(l).append('\n');
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            };
        String message = new ExecHelper().outputToConsumer(getLog(), builder, consumer);
        if (message != null) {
          getLog().warn(message + " while saving logs for service " + service);
        }
      }
    }
  }

  Path createLogDir() throws IOException {
    Path logPath = relativeToCurrentDirectory(logs);
    Files.createDirectories(logPath);
    return logPath;
  }

  void stopWatchProcess() {
    Map<String, StopEventHook> processes = getProcessMap();
    synchronized (processes) {
      StopEventHook hook = processes.remove(composeProject.toString());
      if (hook != null) {
        hook.stopAndRemove();
      }
    }
  }

  void trackWatchProcess(Process process) {
    Map<String, StopEventHook> processes = getProcessMap();

    synchronized (processes) {
      processes.put(composeProject.toString(), new StopEventHook(process));
    }
  }

  private Map<String, StopEventHook> getProcessMap() {
    // hook must be saved in plugin context, since plugin and plugin classloader are released by
    // maven and any static or instance fields are not accessible across goals
    // each `groupId:artifactId` plugin gets own map
    // each module has a separate context map for plugin
    return getPluginContext();
  }

  private static class StopEventHook extends Thread {

    private final Process process;

    private StopEventHook(Process process) {
      this.process = process;
      // safety net for when compose down is not part of build
      Runtime.getRuntime().addShutdownHook(this);
    }

    @Override
    public void run() {
      destroyProcess();
    }

    void stopAndRemove() {
      destroyProcess();
      Runtime.getRuntime().removeShutdownHook(this);
    }

    private void destroyProcess() {
      if (process.isAlive()) {
        process.destroy();
      }
    }
  }
}
