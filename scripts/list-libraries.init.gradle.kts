// Prints every library that ends up in the released app, with its version, for scripts/library-scan.py:
//   ./gradlew -q -I scripts/list-libraries.init.gradle.kts listLibraries
// Build tools and test libraries are left out: they aren't in the app that people install.
allprojects {
    tasks.register("listLibraries") {
        val wanted = setOf("releaseRuntimeClasspath", "runtimeClasspath", "coreLibraryDesugaring")
        val graphs = provider {
            configurations.filter { it.name in wanted && it.isCanBeResolved }.map { it.incoming.resolutionResult }
        }
        doLast {
            for (graph in graphs.get()) for (part in graph.allDependencies) {
                // A library that can't be found would otherwise be missed without a word.
                if (part is org.gradle.api.artifacts.result.UnresolvedDependencyResult) throw GradleException("Not found: ${part.requested}", part.failure)
                val id = (part as org.gradle.api.artifacts.result.ResolvedDependencyResult).selected.id
                if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) println("library ${id.group}:${id.module}:${id.version}")
            }
        }
        notCompatibleWithConfigurationCache("reads the dependency graph")
    }
}
