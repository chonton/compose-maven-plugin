package org.honton.chas.compose.maven.plugin;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;

/** Turn off compose application */
@Mojo(name = "down", defaultPhase = LifecyclePhase.POST_INTEGRATION_TEST, threadSafe = true)
public class ComposeDown extends ComposeLogsGoal {

  @Override
  void doCommands() throws IOException, MojoExecutionException {
    if (!readCompose()) {
      getLog().info("No linked compose file, `compose down` not executed");
      return;
    }

    try {
      stopServicesAndSaveLogs();
    } finally {
      stopWatchProcess();
    }
  }

  private void stopServicesAndSaveLogs() throws IOException, MojoExecutionException {
    try {
      // stop services before saving logs in order to capture shutdown logs
      stopServices();
    } finally {
      try {
        // save logs before removing resources
        saveServiceLogs();
      } finally {
        removeResources();
      }
    }
  }

  private void stopServices() throws IOException, MojoExecutionException {
    CommandBuilder builder = createBuilder("stop");
    // stop all services in linked compose file
    readServices().forEach(builder::addOption);
    executeComposeCommand(builder, timeout);
  }

  private Set<String> readServices() throws IOException {
    Map<String, Object> composeDefinition = readYamlFile(composeFile);
    Map<String, Object> map = (Map<String, Object>) composeDefinition.get("services");
    return map.keySet();
  }

  private void removeResources() throws MojoExecutionException {
    // compose down will remove containers, logs, volumes, and networks
    CommandBuilder builder =
        createBuilder("down").addOption("--remove-orphans").addOption("--volumes");
    executeComposeCommand(builder, timeout);
  }
}
