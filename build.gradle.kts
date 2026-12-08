import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

/**
 * Configuration-cache-compatible task enforcing the strict DAG module dependency rules
 * defined in docs/SPEC.md Section 1.1 & 1.2 across all declared configurations
 * (main, test, androidTest, and variant configurations).
 */
abstract class VerifyModuleDependenciesTask : DefaultTask() {

    @get:Input
    abstract val moduleDependencies: MapProperty<String, Set<String>>

    @get:Input
    abstract val allowedDependencies: MapProperty<String, Set<String>>

    @TaskAction
    fun verify() {
        val graph = moduleDependencies.get()
        val allowedMap = allowedDependencies.get()
        val violations = mutableListOf<String>()

        graph.forEach { (modulePath, declaredDeps) ->
            val allowed = allowedMap[modulePath]
                ?: run {
                    violations += "Unregistered module $modulePath is not listed in SPEC.md DAG rules"
                    return@forEach
                }

            val forbidden = declaredDeps - allowed
            if (forbidden.isNotEmpty()) {
                violations += "Module $modulePath has forbidden project dependencies: $forbidden (allowed: $allowed)"
            }
            if (modulePath.startsWith(":feature:")) {
                val featureDeps = declaredDeps.filter { it.startsWith(":feature:") }
                if (featureDeps.isNotEmpty()) {
                    violations += "Feature module $modulePath must not depend on other feature modules: $featureDeps"
                }
            }
        }

        // Cycle detection via DFS
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun dfs(node: String, stack: List<String>) {
            if (node in visited) return
            if (!visiting.add(node)) {
                violations += "Circular dependency detected: ${(stack + node).joinToString(" -> ")}"
                return
            }
            graph[node].orEmpty().forEach { dep ->
                dfs(dep, stack + node)
            }
            visiting.remove(node)
            visited.add(node)
        }
        graph.keys.forEach { dfs(it, emptyList()) }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "Module DAG verification failed:\n" + violations.joinToString("\n") { " - $it" },
            )
        }
        logger.lifecycle("Module DAG verification passed for ${graph.size} modules.")
    }
}

val allowedModuleDependencies: Map<String, Set<String>> = mapOf(
    ":core:common" to emptySet(),
    ":core:ui" to setOf(":core:common"),
    ":core:media" to setOf(":core:common"),
    ":core:database" to setOf(":core:common"),
    ":core:batch" to setOf(":core:common", ":core:media", ":core:database"),
    ":feature:watermark-remove" to setOf(
        ":core:common",
        ":core:ui",
        ":core:media",
        ":core:database",
        ":core:batch",
    ),
    ":feature:watermark-add" to setOf(
        ":core:common",
        ":core:ui",
        ":core:media",
        ":core:database",
        ":core:batch",
    ),
    ":feature:batch-progress" to setOf(
        ":core:common",
        ":core:ui",
        ":core:batch",
    ),
    ":app" to setOf(
        ":core:common",
        ":core:ui",
        ":core:media",
        ":core:database",
        ":core:batch",
        ":feature:watermark-remove",
        ":feature:watermark-add",
        ":feature:batch-progress",
    ),
)

val verifyModuleDependenciesTask = tasks.register<VerifyModuleDependenciesTask>("verifyModuleDependencies") {
    group = "verification"
    description = "Validates the multi-module DAG dependency rules from SPEC.md"
    allowedDependencies.set(allowedModuleDependencies)
}

gradle.projectsEvaluated {
    val collected = linkedMapOf<String, Set<String>>()
    subprojects.forEach { subproject ->
        if (subproject.childProjects.isNotEmpty()) return@forEach
        val projectDeps: Set<String> = subproject.configurations
            .flatMap { config ->
                config.dependencies.filterIsInstance<ProjectDependency>()
            }
            .map { it.dependencyProject.path }
            .filter { it != subproject.path }
            .toSet()
        collected[subproject.path] = projectDeps
    }
    verifyModuleDependenciesTask.configure {
        moduleDependencies.set(collected)
    }

    // Hook DAG verification into every leaf module's `check` lifecycle task
    subprojects.forEach { subproject ->
        subproject.tasks.matching { it.name == "check" }.configureEach {
            dependsOn(verifyModuleDependenciesTask)
        }
    }
}

tasks.register("check") {
    group = "verification"
    description = "Runs root-level verification checks including module DAG validation"
    dependsOn(verifyModuleDependenciesTask)
}
