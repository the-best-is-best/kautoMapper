package org.github.tbib.automapper.automapperprocessor

import org.github.tbib.automapper.automapperannotations.AutoMapper
import org.github.tbib.automapper.automapperprocessor.core.ImportHandler
import org.github.tbib.automapper.automapperprocessor.core.MapperConfig
import org.github.tbib.automapper.automapperprocessor.core.checkNullability
import org.github.tbib.automapper.automapperprocessor.core.findFunction
import org.github.tbib.automapper.automapperprocessor.core.getCollectionArgumentInfo
import org.github.tbib.automapper.automapperprocessor.core.validateCustomMapper
import org.github.tbib.automapper.automapperprocessor.core.validateCustomReverseMapper
import org.github.tbib.automapper.automapperprocessor.core.validatePropertyMatching
import org.github.tbib.automapper.automapperprocessor.extensions.getArgument
import org.github.tbib.automapper.automapperprocessor.extensions.getCustomMapperAnnotation
import org.github.tbib.automapper.automapperprocessor.extensions.getMappedName
import org.github.tbib.automapper.automapperprocessor.extensions.getMapperFunctionName
import org.github.tbib.automapper.automapperprocessor.extensions.getPrimaryConstructorProperties
import org.github.tbib.automapper.automapperprocessor.extensions.getReverseMapperFunctionName
import org.github.tbib.automapper.automapperprocessor.extensions.hasAnnotation
import org.github.tbib.automapper.automapperprocessor.extensions.isArray
import org.github.tbib.automapper.automapperprocessor.extensions.isCustomDataClass
import org.github.tbib.automapper.automapperprocessor.extensions.isList
import org.github.tbib.automapper.automapperprocessor.extensions.isMap
import org.github.tbib.automapper.automapperprocessor.extensions.isRequiredFor
import org.github.tbib.automapper.automapperprocessor.extensions.isSameTypeAs
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.Nullability
import java.io.OutputStream

class AutoMapperProcessor(
    private val env: SymbolProcessorEnvironment,
) : SymbolProcessor {

    private val logger = env.logger
    private val codeGen = env.codeGenerator

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val annotatedClasses = resolver.getSymbolsWithAnnotation(AutoMapper::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()

        annotatedClasses.forEach { classDecl ->
            val autoMapperAnnotations = classDecl.annotations.filter {
                it.shortName.asString() == "AutoMapper"
            }.toList()
            val isMulti = autoMapperAnnotations.size > 1
            autoMapperAnnotations.forEach { annotation ->
                try {
                    generateMapperFor(classDecl, annotation, resolver, isMulti)
                } catch (e: Exception) {
                    logger.error(
                        "Failed to generate mapper for ${classDecl.simpleName.asString()} to ${
                            annotation.arguments.firstOrNull()?.value
                        }: ${e.message}",
                        classDecl
                    )
                    throw e
                }
            }
        }
        return emptyList()
    }

    private fun generateMapperFor(
        sourceClass: KSClassDeclaration,
        autoMapperAnnotation: KSAnnotation,
        resolver: Resolver,
        isMulti: Boolean
    ) {
        val autoMapperVisibility = env.options["autoMapperVisibility"]?.toBoolean() ?: false
        val config =
            MapperConfig.from(sourceClass, autoMapperAnnotation, autoMapperVisibility, isMulti)
        val targetClass = config.targetClass
        val sourceProps = sourceClass.getAllProperties().toList()
        val targetProps = targetClass.getPrimaryConstructorProperties()

        validatePropertyMatching(sourceClass, targetClass, sourceProps, targetProps, config, logger)

        val importHandler = ImportHandler(config, sourceClass)
        val forwardMappingLines =
            generateForwardMappingLines(sourceProps, targetProps, config, importHandler, resolver)
        val reverseMappingLines = if (config.isReverseEnabled) {
            generateReverseMappingLines(sourceProps, targetProps, config, importHandler, resolver)
        } else null

        val fileContent =
            buildFileContent(config, importHandler, forwardMappingLines, reverseMappingLines)
        writeFile(config.packageName, config.mapperName, sourceClass, fileContent)
    }

    private fun generateForwardMappingLines(
        sourceProps: List<KSPropertyDeclaration>,
        targetProps: List<KSPropertyDeclaration>,
        config: MapperConfig,
        importHandler: ImportHandler,
        resolver: Resolver
    ): List<String> {
        return targetProps.map { targetProp ->
            val targetPropName = targetProp.simpleName.asString()
            val sourceProp =
                sourceProps.find { it.getMappedName(config.targetClass) == targetPropName }

            when {
                targetPropName in config.ignoreKeys -> "$targetPropName = null"
                else -> {
                    if (sourceProp == null) {
                        if (targetPropName in config.defaultValues) {
                            val defaultValue = config.defaultValues[targetPropName]!!
                            importHandler.addImportsFromDefaultValue(
                                defaultValue,
                                config.targetClass,
                                targetPropName
                            )
                            "$targetPropName = $defaultValue"
                        } else {
                            throw IllegalStateException("Validated source property for '$targetPropName' not found.")
                        }
                    } else {
                        val mapped =
                            mapProperty(sourceProp, targetProp, config, importHandler, resolver)
                        if (targetPropName in config.defaultValues) {
                            val defaultValue = config.defaultValues[targetPropName]!!
                            importHandler.addImportsFromDefaultValue(
                                defaultValue,
                                config.targetClass,
                                targetPropName
                            )
                            val assignment = mapped.substringAfter(" = ")
                            "$targetPropName = $assignment ?: $defaultValue"
                        } else {
                            mapped
                        }
                    }
                }
            }
        }
    }

    private fun mapProperty(
        sourceProp: KSPropertyDeclaration,
        targetProp: KSPropertyDeclaration,
        config: MapperConfig,
        importHandler: ImportHandler,
        resolver: Resolver
    ): String {
        val targetPropName = targetProp.simpleName.asString()
        val sourcePropName = sourceProp.simpleName.asString()
        val sourcePropType = sourceProp.type.resolve()
        val targetPropType = targetProp.type.resolve()

        checkNullability(sourceProp, targetProp, config)

        val propName = sourceProp.simpleName.asString()
        val capitalizedPropName = propName.replaceFirstChar { it.uppercase() }
        val targetName = config.targetClass.simpleName.asString()
        val conventionFuncNameWithTarget = "map${capitalizedPropName}To$targetName"
        val conventionFuncName = "map$capitalizedPropName"

        val sourceTypeName = sourcePropType.declaration.simpleName.asString()
        val conventionTypeNameWithTarget = "map${sourceTypeName}To$targetName"
        val conventionTypeName = "map$sourceTypeName"

        val targetTypeName = targetPropType.declaration.simpleName.asString()
        val conventionSourceToTargetType = "map${sourceTypeName}To$targetTypeName"
        val conventionFromSourceToTargetType = "mapFrom${sourceTypeName}To$targetTypeName"
        val conventionTargetTypeNameWithTarget = "map${targetTypeName}To$targetName"
        val conventionTargetTypeName = "map$targetTypeName"
        val conventionToTargetTypeName = "mapTo$targetTypeName"

        val listConventionNames = if ((sourcePropType.isList() || sourcePropType.isArray()) &&
            (targetPropType.isList() || targetPropType.isArray())
        ) {
            val srcArgType = sourcePropType.arguments.firstOrNull()?.type?.resolve()
            val tgtArgType = targetPropType.arguments.firstOrNull()?.type?.resolve()
            val srcArgName = srcArgType?.declaration?.simpleName?.asString()
            val tgtArgName = tgtArgType?.declaration?.simpleName?.asString()

            if (srcArgName != null && tgtArgName != null) {
                listOf(
                    "mapFromList${srcArgName}ToList${tgtArgName}",
                    "mapFromList${srcArgName}",
                    "mapList${srcArgName}"
                )
            } else emptyList()
        } else emptyList()

        val customMapper = sourceProp.getCustomMapperAnnotation() ?: run {
            var func = findFunction(
                resolver,
                config.sourceClass,
                conventionFuncNameWithTarget,
                sourcePropType
            )
                ?: findFunction(resolver, config.sourceClass, conventionFuncName, sourcePropType)
                ?: findFunction(
                    resolver,
                    config.sourceClass,
                    conventionSourceToTargetType,
                    sourcePropType
                )
                ?: findFunction(
                    resolver,
                    config.sourceClass,
                    conventionFromSourceToTargetType,
                    sourcePropType
                )
                ?: findFunction(
                    resolver,
                    config.sourceClass,
                    conventionTargetTypeNameWithTarget,
                    sourcePropType
                )
                ?: findFunction(
                    resolver,
                    config.sourceClass,
                    conventionTargetTypeName,
                    sourcePropType
                )
                ?: findFunction(
                    resolver,
                    config.sourceClass,
                    conventionToTargetTypeName,
                    sourcePropType
                )
                ?: findFunction(
                    resolver,
                    config.sourceClass,
                    conventionTypeNameWithTarget,
                    sourcePropType
                )
                ?: findFunction(resolver, config.sourceClass, conventionTypeName, sourcePropType)

            if (func == null) {
                for (name in listConventionNames) {
                    func = findFunction(resolver, config.sourceClass, name, sourcePropType)
                    if (func != null) break
                }
            }

            if (func != null) {
                val funcName = func.simpleName.asString()
                val isFromParent =
                    func.parameters.firstOrNull()?.type?.resolve()?.declaration == config.sourceClass
                val annotationName =
                    if (isFromParent) "AutoMapperCustomFromParent" else "AutoMapperCustom"
                Triple(annotationName, funcName, "")
            } else null
        }

        val sourceNullable = sourcePropType.nullability == Nullability.NULLABLE
        val hasRequired = sourceProp.isRequiredFor(config.targetClass)
        val hasDefaultValue = config.defaultValues.containsKey(targetPropName)

        if (customMapper != null) {
            val (annotationName, funcName, _) = customMapper
            val func = findFunction(resolver, config.sourceClass, funcName)
            val paramIsNullable =
                func?.parameters?.firstOrNull()?.type?.resolve()?.nullability == Nullability.NULLABLE

            val useNotNullAssertion =
                hasRequired && sourceNullable && !paramIsNullable && !hasDefaultValue
            val accessPrefixCustom =
                if (useNotNullAssertion) "this.$sourcePropName!!" else "this.$sourcePropName"

            validateCustomMapper(
                resolver,
                config.sourceClass,
                funcName,
                sourceProp,
                targetPropType,
                annotationName
            )
            val mapperCall = if (annotationName == "AutoMapperCustomFromParent") {
                "${config.sourceClass.simpleName.asString()}.$funcName(this)"
            } else {
                val qualifiedFunc =
                    if (funcName.contains('.')) funcName else "${config.sourceClass.simpleName.asString()}.$funcName"
                if (!funcName.contains('.')) importHandler.addImport(config.sourceClass.qualifiedName!!.asString())
                "$qualifiedFunc($accessPrefixCustom)"
            }
            return "$targetPropName = $mapperCall"
        }

        val accessPrefix =
            if (hasRequired && sourceNullable && !hasDefaultValue) "this.$sourcePropName!!" else "this.$sourcePropName"
        val sourcePropClassDecl = sourcePropType.declaration as? KSClassDeclaration

        return when {
            sourcePropType.isList() || sourcePropType.isArray() || sourcePropType.isMap() -> {
                val argType = if (sourcePropType.isMap()) {
                    sourcePropType.arguments.getOrNull(1)?.type?.resolve()
                } else {
                    sourcePropType.arguments.getOrNull(0)?.type?.resolve()
                }
                    ?: throw IllegalStateException("Collection argument for '$sourcePropName' not found.")

                val argClassDecl = argType.declaration as? KSClassDeclaration
                val needsItemMapping = argClassDecl?.hasAnnotation("AutoMapper") == true

                val targetArgType = if (targetPropType.isList() || targetPropType.isArray()) {
                    targetPropType.arguments.getOrNull(0)?.type?.resolve()
                } else if (targetPropType.isMap()) {
                    targetPropType.arguments.getOrNull(1)?.type?.resolve()
                } else null

                if (argClassDecl?.isCustomDataClass() == true && !needsItemMapping) {
                    if (targetArgType != null && argType.isSameTypeAs(targetArgType)) {
                        return "$targetPropName = $accessPrefix"
                    }
                    throw IllegalArgumentException(
                        "Error on property '$sourcePropName': The collection contains items of type '${argClassDecl.simpleName.asString()}', " +
                                "which is a custom class but is not annotated with @AutoMapper. Please annotate it or use convention-based mapping (e.g., 'map${sourcePropName.replaceFirstChar { it.uppercase() }}')."
                    )
                }

                if (!needsItemMapping) return "$targetPropName = $accessPrefix"

                val nullSafeOp = if (sourceNullable) "?." else "."
                val mapTransform = if (sourcePropType.isMap()) {
                    "mapValues { it.value.${argClassDecl.getMapperFunctionName()}() }"
                } else {
                    "map { it.${argClassDecl.getMapperFunctionName()}() }"
                }
                val arraySuffix = if (sourcePropType.isArray()) ".toTypedArray()" else ""
                "$targetPropName = $accessPrefix$nullSafeOp$mapTransform$arraySuffix"
            }

            sourcePropClassDecl?.hasAnnotation("AutoMapper") == true -> {
                val nullSafeOp = if (sourceNullable) "?." else "."
                "$targetPropName = $accessPrefix${nullSafeOp}${sourcePropClassDecl.getMapperFunctionName()}()"
            }

            else -> {
                if (sourcePropClassDecl?.isCustomDataClass() == true) {
                    if (sourcePropType.isSameTypeAs(targetPropType)) return "$targetPropName = $accessPrefix"
                    throw IllegalArgumentException(
                        "Error on property '$sourcePropName': The type '${sourcePropClassDecl.simpleName.asString()}' is a custom class " +
                                "but is not annotated with @AutoMapper. The processor cannot map it automatically. " +
                                "Please add @AutoMapper to the class or use convention-based mapping (e.g., 'map${sourcePropName.replaceFirstChar { it.uppercase() }}')."
                    )
                }

                if (!sourcePropType.isSameTypeAs(targetPropType)) {
                    throw IllegalArgumentException(
                        "Type Mismatch for property '$sourcePropName': " +
                                "Source type is '${sourcePropType.declaration.qualifiedName?.asString()}' but " +
                                "target type is '${targetPropType.declaration.qualifiedName?.asString()}'.\n" +
                                "To fix this, use convention-based mapping (e.g., 'map${sourcePropName.replaceFirstChar { it.uppercase() }}') to provide a manual conversion function."
                    )
                }
                "$targetPropName = $accessPrefix"
            }
        }
    }

    private fun generateReverseMappingLines(
        sourceProps: List<KSPropertyDeclaration>,
        targetProps: List<KSPropertyDeclaration>,
        config: MapperConfig,
        importHandler: ImportHandler,
        resolver: Resolver
    ): List<String> {

        return sourceProps.mapNotNull { sourceProp ->
            val sourcePropName = sourceProp.simpleName.asString()
            val mappedName = sourceProp.getMappedName(config.targetClass)
            val targetProp = targetProps.firstOrNull { it.simpleName.asString() == mappedName }
                ?: return@mapNotNull null

            val sourcePropType = sourceProp.type.resolve()
            val targetPropType = targetProp.type.resolve()
            val isNullable = sourcePropType.nullability == Nullability.NULLABLE
            val nullSafeOp = if (isNullable) "?." else "."
            val accessPrefix = "this.${targetProp.simpleName.asString()}"

            val propName = sourceProp.simpleName.asString()
            val capitalizedPropName = propName.replaceFirstChar { it.uppercase() }
            val sourceName = config.sourceClass.simpleName.asString()
            val targetName = config.targetClass.simpleName.asString()
            val conventionReverseNameWithTarget = "reverseMap${capitalizedPropName}To$targetName"
            val conventionReverseName = "reverseMap$capitalizedPropName"

            val targetTypeName = targetPropType.declaration.simpleName.asString()
            val conventionTypeReverseWithTarget = "reverseMap${targetTypeName}To$sourceName"
            val conventionTypeReverse = "reverseMap$targetTypeName"
            val conventionFromTypeReverse = "reverseMapFrom$targetTypeName"

            val sourceTypeName = sourcePropType.declaration.simpleName.asString()
            val conventionTargetToSourceType = "reverseMap${targetTypeName}To$sourceTypeName"
            val conventionFromTargetToSourceType =
                "reverseMapFrom${targetTypeName}To$sourceTypeName"
            val conventionSourceTypeReverseWithTarget = "reverseMap${sourceTypeName}To$sourceName"
            val conventionSourceTypeReverse = "reverseMap$sourceTypeName"

            val listReverseConventionNames =
                if ((targetPropType.isList() || targetPropType.isArray()) &&
                    (sourcePropType.isList() || sourcePropType.isArray())
                ) {
                    val tgtArgType = targetPropType.arguments.firstOrNull()?.type?.resolve()
                    val srcArgType = sourcePropType.arguments.firstOrNull()?.type?.resolve()
                    val tgtArgName = tgtArgType?.declaration?.simpleName?.asString()
                    val srcArgName = srcArgType?.declaration?.simpleName?.asString()

                    if (tgtArgName != null && srcArgName != null) {
                        listOf(
                            "reverseMapFromList${tgtArgName}ToList${srcArgName}",
                            "reverseMapFromList${tgtArgName}",
                            "reverseMapList${tgtArgName}"
                        )
                    } else emptyList()
                } else emptyList()

            val customMapper = sourceProp.getCustomMapperAnnotation() ?: run {
                var func = findFunction(
                    resolver,
                    config.sourceClass,
                    conventionReverseNameWithTarget,
                    targetPropType
                )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionReverseName,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionTargetToSourceType,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionFromTargetToSourceType,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionSourceTypeReverseWithTarget,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionSourceTypeReverse,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionTypeReverseWithTarget,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionTypeReverse,
                        targetPropType
                    )
                    ?: findFunction(
                        resolver,
                        config.sourceClass,
                        conventionFromTypeReverse,
                        targetPropType
                    )

                if (func == null) {
                    for (name in listReverseConventionNames) {
                        func = findFunction(resolver, config.sourceClass, name, targetPropType)
                        if (func != null) break
                    }
                }

                if (func != null) {
                    val funcName = func.simpleName.asString()
                    val isFromParent =
                        func.parameters.firstOrNull()?.type?.resolve()?.declaration == config.targetClass
                    val annotationName =
                        if (isFromParent) "AutoMapperCustomFromParent" else "AutoMapperCustom"
                    Triple(annotationName, "", funcName)
                } else null
            }

            if (customMapper != null) {
                val (annotationName, _, reverseFuncName) = customMapper
                if (reverseFuncName.isNotEmpty()) {
                    validateCustomReverseMapper(
                        resolver,
                        config.sourceClass,
                        config.targetClass,
                        reverseFuncName,
                        targetProp,
                        sourcePropType,
                        annotationName
                    )
                    val mapperCall = if (annotationName == "AutoMapperCustomFromParent") {
                        "${config.sourceClass.simpleName.asString()}.$reverseFuncName(this)"
                    } else {
                        val qualifiedFunc =
                            if (reverseFuncName.contains('.')) reverseFuncName else "${config.sourceClass.simpleName.asString()}.$reverseFuncName"
                        if (!reverseFuncName.contains('.')) importHandler.addImport(config.sourceClass.qualifiedName!!.asString())
                        "$qualifiedFunc(this.${targetProp.simpleName.asString()})"
                    }
                    return@mapNotNull "$sourcePropName = $mapperCall"
                }
                if (!sourcePropType.isSameTypeAs(targetPropType)) {
                    throw IllegalArgumentException(
                        "Custom reverse mapper error on '${config.sourceClass.simpleName.asString()}.${sourceProp.simpleName.asString()}': " +
                                "A custom forward mapper was provided, but the types are different. You must provide a reverse mapping function (e.g., 'reverseMap${sourcePropName.replaceFirstChar { it.uppercase() }}') for reverse mapping."
                    )
                }
            }

            val assignment = when {
                sourcePropType.isList() || sourcePropType.isArray() || sourcePropType.isMap() -> {
                    val (argType, _) = getCollectionArgumentInfo(sourcePropType)
                    val argClassDecl = argType?.declaration as? KSClassDeclaration
                    val autoMapperAnnotation =
                        argClassDecl?.annotations?.firstOrNull { it.shortName.asString() == "AutoMapper" }

                    if (autoMapperAnnotation != null) {
                        if (!autoMapperAnnotation.getArgument("reverse", false)) {
                            throw IllegalArgumentException(
                                "Property '$sourcePropName' items type '${argClassDecl.simpleName.asString()}' " +
                                        "does not have @AutoMapper(reverse=true). This is required for reverse mapping in '${config.sourceClass.simpleName.asString()}'."
                            )
                        }
                        val funcName = argClassDecl.getReverseMapperFunctionName()
                        val mapLogic = when {
                            sourcePropType.isMap() -> "mapValues { it.value.$funcName() }"
                            else -> "map { it.$funcName() }"
                        }
                        val arraySuffix = if (sourcePropType.isArray()) ".toTypedArray()" else ""
                        "$accessPrefix$nullSafeOp$mapLogic$arraySuffix"
                    } else {
                        val targetArgType =
                            if (targetPropType.isList() || targetPropType.isArray()) {
                                targetPropType.arguments.getOrNull(0)?.type?.resolve()
                            } else if (targetPropType.isMap()) {
                                targetPropType.arguments.getOrNull(1)?.type?.resolve()
                            } else null

                        if (argType != null && targetArgType != null && !argType.isSameTypeAs(
                                targetArgType
                            )
                        ) {
                            if (argClassDecl?.isCustomDataClass() == true) {
                                throw IllegalArgumentException(
                                    "Property '$sourcePropName' items type '${argClassDecl.simpleName.asString()}' " +
                                            "is a custom class but is missing the @AutoMapper annotation, " +
                                            "which is required for reverse mapping in '${config.sourceClass.simpleName.asString()}'."
                                )
                            }
                        }
                        accessPrefix
                    }
                }

                (sourcePropType.declaration as? KSClassDeclaration)?.let {
                    it.isCustomDataClass()
                } == true -> {
                    val sourcePropClassDecl = sourcePropType.declaration as KSClassDeclaration
                    val autoMapperAnnotation =
                        sourcePropClassDecl.annotations.firstOrNull { it.shortName.asString() == "AutoMapper" }

                    if (autoMapperAnnotation != null) {
                        if (!autoMapperAnnotation.getArgument("reverse", false)) {
                            throw IllegalArgumentException(
                                "Property '$sourcePropName' type '${sourcePropClassDecl.simpleName.asString()}' " +
                                        "does not have @AutoMapper(reverse=true). This is required for reverse mapping in '${config.sourceClass.simpleName.asString()}'."
                            )
                        }
                        val funcName = sourcePropClassDecl.getReverseMapperFunctionName()
                        "$accessPrefix$nullSafeOp$funcName()"
                    } else {
                        if (!sourcePropType.isSameTypeAs(targetPropType)) {
                            throw IllegalArgumentException(
                                "Property '$sourcePropName' type '${sourcePropClassDecl.simpleName.asString()}' " +
                                        "is a custom class but is missing the @AutoMapper annotation, " +
                                        "which is required for reverse mapping in '${config.sourceClass.simpleName.asString()}'."
                            )
                        }
                        accessPrefix
                    }
                }

                else -> accessPrefix
            }
            "$sourcePropName = $assignment"
        }
    }

    private fun buildFileContent(
        config: MapperConfig,
        importHandler: ImportHandler,
        forwardLines: List<String>,
        reverseLines: List<String>?
    ): String {
        return buildString {
            if (config.optInAnnotationString.isNotBlank()) {
                appendLine(config.optInAnnotationString)
                appendLine()
            }
            appendLine("package ${config.packageName}")
            appendLine()
            appendLine(importHandler.getImportStatements())
            appendLine("// Auto-generated by AutoMapper KSP. Do not edit!")
            appendLine("${config.visibilityModifier} fun ${config.sourceClass.simpleName.asString()}.${config.mapFunctionName}(): ${config.targetClass.simpleName.asString()} {")
            appendLine("    return ${config.targetClass.simpleName.asString()}(")
            appendLine(forwardLines.joinToString(separator = ",\n") { "    $it" })
            appendLine("    )")
            appendLine("}")

            if (reverseLines != null) {
                appendLine()
                appendLine("${config.visibilityModifier} fun ${config.targetClass.simpleName.asString()}.${config.reverseMapFunctionName}(): ${config.sourceClass.simpleName.asString()} {")
                appendLine("    return ${config.sourceClass.simpleName.asString()}(")
                appendLine(reverseLines.joinToString(separator = ",\n") { "    $it" })
                appendLine("    )")
                appendLine("}")
            }
        }
    }

    private fun writeFile(
        packageName: String,
        fileName: String,
        sourceClass: KSClassDeclaration,
        content: String
    ) {
        val file: OutputStream = codeGen.createNewFile(
            Dependencies(false, sourceClass.containingFile!!),
            packageName,
            fileName
        )
        file.write(content.toByteArray())
        file.close()
    }
}
