package kronstadt.buildlogic

import org.gradle.api.tasks.testing.Test
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * Makes this contract test task run only the classes of partition `-PcontractPartition=<index>/<count>`, so CI can
 * run the partitions in parallel jobs. Without the property it runs every contract test, as before.
 *
 * A contract test class is one annotated `@Tag("contract")`; each module's classes are partitioned on their own.
 * A partition that gets no classes from this module passes.
 */
fun Test.runContractPartition() {
    val property = project.providers.gradleProperty("contractPartition").orNull ?: return
    val partition = ContractPartition.parse(property)
    failOnNoDiscoveredTests.set(false)
    val classesDirs = testClassesDirs
    val task = this
    doFirst {
        val classes = contractTestClasses(classesDirs)
        val selected = partition.select(classes)
        for (excluded in classes - selected.toSet()) {
            val classFile = excluded.replace('.', '/')
            // Its nested classes too, which JUnit runs as part of it.
            task.exclude("$classFile.class", "$classFile$*.class")
        }
        logger.lifecycle(
            "Contract partition ${partition.index}/${partition.count} of $path runs ${selected.size} of ${classes.size} classes: " +
                selected.joinToString { it.substringAfterLast('.') },
        )
    }
}

/** The fully qualified names of the classes in [classesDirs] annotated `@Tag("contract")`. */
private fun contractTestClasses(classesDirs: Iterable<File>): List<String> =
    classesDirs.filter { it.isDirectory }
        .flatMap { dir -> dir.walk().filter { it.isFile && it.extension == "class" }.toList() }
        .mapNotNull { contractTestClassName(it.readBytes()) }

/** The class's fully qualified name if it is annotated `@Tag("contract")`, else null. */
private fun contractTestClassName(bytes: ByteArray): String? {
    var name: String? = null
    var tagged = false
    val visitor = object : ClassVisitor(Opcodes.ASM9) {
        override fun visit(version: Int, access: Int, className: String, signature: String?, superName: String?, interfaces: Array<out String>?) {
            name = className
        }

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? =
            if (descriptor != "Lorg/junit/jupiter/api/Tag;") null
            else object : AnnotationVisitor(Opcodes.ASM9) {
                override fun visit(attribute: String?, value: Any?) {
                    if (attribute == "value" && value == "contract") tagged = true
                }
            }
    }
    ClassReader(bytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return if (tagged) name?.replace('/', '.') else null
}
