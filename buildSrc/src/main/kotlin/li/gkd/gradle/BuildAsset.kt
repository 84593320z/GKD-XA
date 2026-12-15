package li.gkd.gradle

import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider

class BuildAssetAdapter<AndroidComponentsT, VariantT : Any>(
    val onVariants: (
        androidComponents: AndroidComponentsT,
        action: Action<VariantT>,
    ) -> Unit,
    val addGeneratedSourceDirectory: (
        variant: VariantT,
        task: TaskProvider<GenerateSourcePathsTask>,
    ) -> Unit,
)

fun <AndroidComponentsT, VariantT : Any> Project.configureBuildAssets(
    androidComponents: AndroidComponentsT,
    adapter: BuildAssetAdapter<AndroidComponentsT, VariantT>,
) {
    val generateSourcePaths = registerSourcePathsTask(this.gitInfo.commitId)
    adapter.onVariants(
        androidComponents,
        object : Action<VariantT> {
            override fun execute(variant: VariantT) {
                adapter.addGeneratedSourceDirectory(variant, generateSourcePaths)
            }
        },
    )
}
