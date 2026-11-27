package com.dede.discovery;

import com.dede.domain.GraphService;
import com.dede.domain.model.*;
import com.dede.exception.ErrorCode;
import com.dede.exception.ParseException;
import com.dede.exception.ConfigurationException;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.*;

@Component
public class SourceParser implements ProjectParser {

    /** On method nodes: source line ranges, "begin-end[,begin-end...]" (several for overloads). */
    public static final String PROP_LINES = "lines";
    /** Class property: every adaptTo(Session.class) only feeds QueryBuilder.createQuery(). */
    public static final String PROP_SESSION_FOR_QUERY_BUILDER_ONLY = "jcr.sessionForQueryBuilderOnly";


    private static final Logger log = LoggerFactory.getLogger(SourceParser.class);

    private final GraphService graphService;
    private final JavaParser javaParser;
    private final ObjectMapper objectMapper;
    private final List<AnnotationMapping.Mapping> activeMappings = new ArrayList<>();

    public SourceParser(GraphService graphService) {
        this.graphService = graphService;
        // BLEEDING_EDGE: the default ParserConfiguration silently rejects records,
        // switch expressions, pattern-matching instanceof, text blocks, and sealed
        // classes (Java 14+), which blinds this parser -- the core class/graph
        // builder -- on any modern AEM Cloud Service project.
        this.javaParser = new JavaParser(new ParserConfiguration()
            .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
        this.objectMapper = new ObjectMapper();
        loadDefaultProfile();
    }

    /**
     * Load the default AEM profile from classpath if profiles directory doesn't exist.
     */
    private void loadDefaultProfile() {
        try {
            File profileFile = new File("profiles/aem.json");
            if (profileFile.exists()) {
                AnnotationMapping mapping = objectMapper.readValue(profileFile, AnnotationMapping.class);
                activeMappings.addAll(mapping.getMappings());
                log.info("Loaded default profile from file: aem ({} mappings)", mapping.getMappings().size());
            } else {
                // Try to load from classpath
                try (InputStream is = getClass().getResourceAsStream("/profiles/aem.json")) {
                    if (is != null) {
                        AnnotationMapping mapping = objectMapper.readValue(is, AnnotationMapping.class);
                        activeMappings.addAll(mapping.getMappings());
                        log.info("Loaded default profile from classpath: aem ({} mappings)", mapping.getMappings().size());
                    }
                }
            }
        } catch (IOException e) {
            log.debug("Could not load default profile: {}", e.getMessage());
        }
    }

    @Override
    public boolean supports(Path path) {
        return path.toString().endsWith(".java");
    }

    /**
     * Load multiple profiles and merge their mappings.
     *
     * Checks the filesystem first (profiles/&lt;name&gt;.json relative to the
     * current working directory, or name as a direct path) so genuine custom
     * profiles still work, then falls back to /profiles/&lt;name&gt;.json on the
     * classpath -- the same fallback loadDefaultProfile() already has. Without
     * this, every real invocation of the packaged jar/Docker image/Maven plugin
     * (i.e. run from anywhere other than dede-java's own source checkout, which
     * is effectively all real usage) silently loaded zero mappings here: this
     * method always runs on every scan and always clears activeMappings first,
     * so a failed lookup left the core @Model/@Component/@Reference/
     * @SlingServletResourceTypes relationship-building mappings empty with only
     * a WARN-level log to notice by.
     */
    public void loadProfiles(String[] profileNames) {
        activeMappings.clear();
        for (String name : profileNames) {
            try {
                File profileFile = new File("profiles/" + name + ".json");
                if (!profileFile.exists()) {
                    profileFile = new File(name); // Try direct path
                }

                if (profileFile.exists()) {
                    AnnotationMapping mapping = objectMapper.readValue(profileFile, AnnotationMapping.class);
                    activeMappings.addAll(mapping.getMappings());
                    log.info("Loaded profile: {} ({} mappings)", name, mapping.getMappings().size());
                    continue;
                }

                try (InputStream is = getClass().getResourceAsStream("/profiles/" + name + ".json")) {
                    if (is != null) {
                        AnnotationMapping mapping = objectMapper.readValue(is, AnnotationMapping.class);
                        activeMappings.addAll(mapping.getMappings());
                        log.info("Loaded profile from classpath: {} ({} mappings)", name, mapping.getMappings().size());
                    } else {
                        log.warn("Profile not found: {}", name);
                    }
                }
            } catch (IOException e) {
                log.error("Failed to load profile {}: {}", name, e.getMessage(), e);
                throw new ConfigurationException(ErrorCode.PROFILE_PARSE_ERROR,
                    "Failed to load profile: " + name, name, e);
            }
        }
    }

    @Override
    public void parse(Path filePath) {
        log.debug("Parsing Java file: {}", filePath);
        try {
            ParseResult<CompilationUnit> result = javaParser.parse(filePath);
            if (result.isSuccessful() && result.getResult().isPresent()) {
                CompilationUnit cu = result.getResult().get();
                visitCompilationUnit(cu, filePath.toString());
                log.trace("Successfully parsed: {}", filePath);
            } else {
                log.warn("Failed to parse Java file: {} - {}", filePath,
                    result.getProblems().isEmpty() ? "Unknown error" : result.getProblems().get(0).getMessage());
            }
        } catch (IOException e) {
            log.error("I/O error while parsing {}: {}", filePath, e.getMessage(), e);
            throw new ParseException(ErrorCode.JAVA_PARSE_ERROR,
                "Failed to parse Java file: " + e.getMessage(), filePath, e);
        }
    }

    private void visitCompilationUnit(CompilationUnit cu, String filePath) {
        String packageName = cu.getPackageDeclaration()
                .map(pd -> pd.getNameAsString())
                .orElse("default");

        CodeNode packageNode = new CodeNode("pkg:" + packageName, packageName, NodeType.PACKAGE, packageName, null);
        graphService.addNode(packageNode);

        String imports = cu.getImports().stream()
                .map(i -> i.getNameAsString())
                .collect(java.util.stream.Collectors.joining(","));

        cu.getTypes().forEach(type -> {
            visitType(type, packageNode, filePath);
            // Attach imports to the class node for legacy analysis
            String fullSignature = packageName + "." + type.getNameAsString();
            graphService.findNodeById("class:" + fullSignature).ifPresent(n -> {
                n.getProperties().put("imports", imports);
            });
        });
    }

    private void visitType(TypeDeclaration<?> type, CodeNode parentPackage, String filePath) {
        String typeName = type.getNameAsString();
        String fullSignature = parentPackage.getName() + "." + typeName;
        boolean isInterface = type.isClassOrInterfaceDeclaration() &&
                ((ClassOrInterfaceDeclaration) type).isInterface();
        NodeType nodeType = isInterface ? NodeType.INTERFACE : NodeType.CLASS;

        CodeNode classNode = new CodeNode("class:" + fullSignature, typeName, nodeType, fullSignature, filePath);
        graphService.addNode(classNode);
        graphService.addEdge(parentPackage, classNode, RelationshipType.CONTAINS);

        // Detect extends/implements relationships
        if (type.isClassOrInterfaceDeclaration()) {
            ClassOrInterfaceDeclaration coid = (ClassOrInterfaceDeclaration) type;

            // Handle extends (class inheritance or interface extension)
            for (ClassOrInterfaceType extendedType : coid.getExtendedTypes()) {
                String extendedName = extendedType.getNameAsString();
                CodeNode superNode = new CodeNode("class:" + extendedName, extendedName,
                        isInterface ? NodeType.INTERFACE : NodeType.CLASS, extendedName, null);
                graphService.addNode(superNode);
                graphService.addEdge(classNode, superNode, RelationshipType.EXTENDS);
            }

            // Handle implements (class implementing interfaces)
            for (ClassOrInterfaceType implementedType : coid.getImplementedTypes()) {
                String interfaceName = implementedType.getNameAsString();
                CodeNode interfaceNode = new CodeNode("interface:" + interfaceName, interfaceName,
                        NodeType.INTERFACE, interfaceName, null);
                graphService.addNode(interfaceNode);
                graphService.addEdge(classNode, interfaceNode, RelationshipType.IMPLEMENTS);
            }
        }

        // 1. Core OSGi @Component (always on) - with enhanced service detection
        type.getAnnotationByName("Component").ifPresent(a -> {
            classNode.setType(NodeType.OSGI_COMPONENT);
            // Handle both service = X.class and service = {X.class, Y.class}
            getAttributeValues(a, "service").forEach(svc -> {
                CodeNode svcNode = new CodeNode("svc:" + svc, svc, NodeType.OSGI_SERVICE, svc, null);
                graphService.addNode(svcNode);
                graphService.addEdge(classNode, svcNode, RelationshipType.PROVIDES);
            });
        });

        // 2. Sling @Model annotation - special handling for AEM
        type.getAnnotationByName("Model").ifPresent(a -> {
            classNode.setType(NodeType.SLING_MODEL);

            // Handle resourceType (singular - common in Core Components)
            getAttributeValues(a, "resourceType").forEach(resType -> {
                CodeNode resTypeNode = new CodeNode(com.dede.domain.model.ResourceTypes.nodeId(resType), resType,
                        NodeType.JCR_RESOURCE_TYPE, resType, null);
                graphService.addNode(resTypeNode);
                graphService.addEdge(classNode, resTypeNode, RelationshipType.INSTANTIATED_BY);
            });

            // Handle adapters - what this model can be adapted to
            getAttributeValues(a, "adapters").forEach(adapter -> {
                CodeNode adapterNode = new CodeNode("interface:" + adapter, adapter,
                        NodeType.INTERFACE, adapter, null);
                graphService.addNode(adapterNode);
                graphService.addEdge(classNode, adapterNode, RelationshipType.IMPLEMENTS);
            });

            // Handle adaptables - what can adapt TO this model
            getAttributeValues(a, "adaptables").forEach(adaptable -> {
                CodeNode adaptableNode = new CodeNode("adaptable:" + adaptable, adaptable,
                        NodeType.CLASS, adaptable, null);
                graphService.addNode(adaptableNode);
                graphService.addEdge(adaptableNode, classNode, RelationshipType.ADAPTS_TO);
            });
        });

        // 3. Composed Profile Mappings (for other annotations)
        for (AnnotationMapping.Mapping m : activeMappings) {
            type.getAnnotationByName(m.getAnnotationName()).ifPresent(a -> {
                // If classType is specified, update the class node's type
                if (m.getClassType() != null && !m.getClassType().isEmpty()) {
                    classNode.setType(NodeType.valueOf(m.getClassType()));
                }

                getAttributeValues(a, m.getAttributeName()).forEach(cleanVal -> {
                    if (!cleanVal.isEmpty()) {
                        CodeNode dynamicNode = new CodeNode(m.getIdPrefix() + cleanVal, cleanVal,
                                NodeType.valueOf(m.getNodeType()), cleanVal, null);
                        graphService.addNode(dynamicNode);
                        graphService.addEdge(classNode, dynamicNode, RelationshipType.valueOf(m.getRelationship()));
                    }
                });
            });
        }

        // Visit methods & fields...
        type.getMethods().forEach(method -> visitMethod(method, classNode, filePath));

        // Detect manual adaptTo() and getService() calls
        type.findAll(com.github.javaparser.ast.expr.MethodCallExpr.class).forEach(call -> {
            String methodName = call.getNameAsString();
            if (methodName.equals("adaptTo") || methodName.equals("getService")) {
                call.getArguments().stream()
                    .filter(arg -> arg.toString().contains(".class"))
                    .findFirst()
                    .ifPresent(arg -> {
                        String target = arg.toString().replace(".class", "");
                        RelationshipType relType = methodName.equals("adaptTo") 
                            ? RelationshipType.DYNAMIC_ADAPTS_TO 
                            : RelationshipType.DYNAMIC_CONSUMES;

                        CodeNode targetNode = new CodeNode("svc:" + target, target, 
                            methodName.equals("adaptTo") ? NodeType.SLING_MODEL : NodeType.OSGI_SERVICE, 
                            target, null);
                        graphService.addNode(targetNode);
                        graphService.addEdge(classNode, targetNode, relType, 70); // Heuristic confidence
                    });
            }
        });

        // A Session obtained only to hand to QueryBuilder.createQuery(..., session) is the
        // documented QueryBuilder API, not direct JCR work; record it so the readiness check can tell.
        List<MethodCallExpr> sessionAdapts = type.findAll(MethodCallExpr.class).stream()
            .filter(call -> call.getNameAsString().equals("adaptTo"))
            .filter(call -> call.getArguments().stream()
                .anyMatch(arg -> arg.toString().matches("(javax\\.jcr\\.)?Session\\.class")))
            .toList();
        if (!sessionAdapts.isEmpty() && sessionAdapts.stream().allMatch(SourceParser::isQueryBuilderArgument)) {
            graphService.findNodeById(classNode.getId()).orElse(classNode)
                .getProperties().put(PROP_SESSION_FOR_QUERY_BUILDER_ONLY, "true");
        }

        type.getFields().forEach(field -> {
            field.getVariables().forEach(v -> {
                String fieldType = v.getTypeAsString();
                String fieldName = v.getNameAsString();

                // OSGi service injections
                boolean isOsgiInjected = field.getAnnotations().stream()
                        .anyMatch(an -> an.getNameAsString().matches("Reference|OSGiService"));
                if (isOsgiInjected) {
                    CodeNode svcNode = new CodeNode("svc:" + fieldType, fieldType, NodeType.OSGI_SERVICE, fieldType, null);
                    graphService.addNode(svcNode);
                    graphService.addEdge(classNode, svcNode, RelationshipType.CONSUMES);
                }

                // Sling Model field injections
                field.getAnnotations().forEach(ann -> {
                    String annName = ann.getNameAsString();
                    switch (annName) {
                        case "ChildResource" -> {
                            String childName = getAttribute(ann, "name").orElse(fieldName);
                            CodeNode childNode = new CodeNode("child:" + childName, childName, NodeType.JCR_RESOURCE_TYPE, childName, null);
                            graphService.addNode(childNode);
                            graphService.addEdge(classNode, childNode, RelationshipType.INJECTS_CHILD);
                        }
                        case "ValueMapValue" -> {
                            String propName = getAttribute(ann, "name").orElse(fieldName);
                            CodeNode propNode = new CodeNode("prop:" + propName, propName, NodeType.FIELD, propName, null);
                            graphService.addNode(propNode);
                            graphService.addEdge(classNode, propNode, RelationshipType.INJECTS_VALUE);
                        }
                        case "Self", "SlingObject", "ScriptVariable" -> {
                            CodeNode reqNode = new CodeNode("sling:" + fieldType, fieldType, NodeType.SLING_MODEL, fieldType, null);
                            graphService.addNode(reqNode);
                            graphService.addEdge(classNode, reqNode, RelationshipType.INJECTS_REQUEST);
                        }
                        case "Inject" -> {
                            // Generic @Inject - could be OSGi service or Sling Model injection
                            CodeNode injectNode = new CodeNode("inject:" + fieldType, fieldType, NodeType.OSGI_SERVICE, fieldType, null);
                            graphService.addNode(injectNode);
                            graphService.addEdge(classNode, injectNode, RelationshipType.CONSUMES, 60); // Lower confidence
                        }
                    }
                });
            });
        });
    }

    private void visitMethod(MethodDeclaration method, CodeNode parentClass, String filePath) {
        String methodName = method.getNameAsString();
        String fullSignature = parentClass.getSignature() + "." + methodName + "()";
        CodeNode methodNode = new CodeNode("method:" + fullSignature, methodName, NodeType.METHOD, fullSignature, filePath);
        graphService.addNode(methodNode);
        // Line range(s), so a finding can be tied to the method it is in. Overloads share one node.
        CodeNode stored = graphService.findNodeById(methodNode.getId()).orElse(methodNode);
        method.getRange().ifPresent(r -> stored.getProperties().merge(PROP_LINES,
            r.begin.line + "-" + r.end.line, (a, b) -> a + "," + b));
        graphService.addEdge(parentClass, methodNode, RelationshipType.DECLARES);

        // Track method invocations (CALLS edges)
        method.findAll(MethodCallExpr.class).forEach(call -> {
            String calledMethod = call.getNameAsString();

            // Try to determine the target class from scope
            String targetClass = call.getScope()
                .map(scope -> {
                    // Handle common patterns: this.method(), instance.method(), ClassName.staticMethod()
                    String scopeStr = scope.toString();
                    if (scopeStr.equals("this") || scopeStr.equals("super")) {
                        return parentClass.getSignature();
                    }
                    // For qualified calls like service.doSomething(), use the scope as hint
                    return scopeStr;
                })
                .orElse(parentClass.getSignature()); // Local method call within same class

            String calledSignature = targetClass + "." + calledMethod + "()";
            CodeNode calledNode = new CodeNode("method:" + calledSignature, calledMethod,
                NodeType.METHOD, calledSignature, null);
            graphService.addNode(calledNode);
            graphService.addEdge(methodNode, calledNode, RelationshipType.CALLS);
        });
    }

    /**
     * True if the adaptTo(Session.class) result is passed straight to createQuery(...), or stored in
     * a local variable that is only ever passed to createQuery(...) or null-checked.
     */
    static boolean isQueryBuilderArgument(MethodCallExpr adaptTo) {
        com.github.javaparser.ast.Node expr = adaptTo;
        while (expr.getParentNode().orElse(null) instanceof CastExpr
                || expr.getParentNode().orElse(null) instanceof EnclosedExpr) {
            expr = expr.getParentNode().get();
        }
        com.github.javaparser.ast.Node parent = expr.getParentNode().orElse(null);
        if (isCreateQueryArgument(parent, expr)) {
            return true;
        }
        if (parent instanceof com.github.javaparser.ast.body.VariableDeclarator var) {
            String name = var.getNameAsString();
            com.github.javaparser.ast.Node scope = var.findAncestor(MethodDeclaration.class)
                .map(m -> (com.github.javaparser.ast.Node) m).orElse(null);
            if (scope == null) {
                return false;
            }
            List<NameExpr> uses = scope.findAll(NameExpr.class, n -> n.getNameAsString().equals(name));
            return !uses.isEmpty() && uses.stream().allMatch(use -> {
                com.github.javaparser.ast.Node useParent = use.getParentNode().orElse(null);
                return isCreateQueryArgument(useParent, use)
                    || (useParent instanceof BinaryExpr bin && (bin.getLeft().isNullLiteralExpr()
                        || bin.getRight().isNullLiteralExpr()));
            });
        }
        return false;
    }

    private static boolean isCreateQueryArgument(com.github.javaparser.ast.Node parent,
                                                 com.github.javaparser.ast.Node arg) {
        return parent instanceof MethodCallExpr call
            && call.getNameAsString().equals("createQuery")
            && call.getArguments().stream().anyMatch(a -> a == arg);
    }

    private Optional<String> getAttribute(AnnotationExpr a, String attrName) {
        if (a.isNormalAnnotationExpr()) {
            return a.asNormalAnnotationExpr().getPairs().stream()
                    .filter(p -> p.getNameAsString().equals(attrName))
                    .map(p -> p.getValue().toString().replace("\"", ""))
                    .findFirst();
        } else if (a.isSingleMemberAnnotationExpr() && attrName.equals("value")) {
            return Optional.of(a.asSingleMemberAnnotationExpr().getMemberValue().toString().replace("\"", ""));
        }
        return Optional.empty();
    }

    /**
     * Get all values from an annotation attribute, handling:
     * - String literals: "value"
     * - Class literals: SomeClass.class
     * - Field access: ClassName.CONSTANT
     * - Arrays: {value1, value2}
     */
    private List<String> getAttributeValues(AnnotationExpr a, String attrName) {
        List<String> values = new ArrayList<>();

        Expression expr = null;
        if (a.isNormalAnnotationExpr()) {
            for (var pair : a.asNormalAnnotationExpr().getPairs()) {
                if (pair.getNameAsString().equals(attrName)) {
                    expr = pair.getValue();
                    break;
                }
            }
        } else if (a.isSingleMemberAnnotationExpr() && attrName.equals("value")) {
            expr = a.asSingleMemberAnnotationExpr().getMemberValue();
        }

        if (expr != null) {
            extractValuesFromExpression(expr, values);
        }

        return values;
    }

    /**
     * Extract values from various expression types.
     */
    private void extractValuesFromExpression(Expression expr, List<String> values) {
        if (expr.isArrayInitializerExpr()) {
            // Handle arrays: {X.class, Y.class} or {"value1", "value2"}
            expr.asArrayInitializerExpr().getValues().forEach(v -> extractValuesFromExpression(v, values));
        } else if (expr.isClassExpr()) {
            // Handle class literals: SomeClass.class
            String className = expr.asClassExpr().getType().asString();
            values.add(cleanClassName(className));
        } else if (expr.isFieldAccessExpr()) {
            // Handle field access: ClassName.CONSTANT or SomeClass.class
            FieldAccessExpr fae = expr.asFieldAccessExpr();
            if (fae.getNameAsString().equals("class")) {
                // It's a class literal like TransformerFactory.class
                values.add(cleanClassName(fae.getScope().toString()));
            } else {
                // A constant reference like BylineImpl.RESOURCE_TYPE: resolve it when the
                // constant is declared in this file (the usual @Model(resourceType = ...)
                // pattern); otherwise keep the symbolic text.
                values.add(resolveConstant(expr, fae.getScope().toString(), fae.getNameAsString())
                    .orElse(fae.toString()));
            }
        } else if (expr.isStringLiteralExpr()) {
            // Handle string literals: "value"
            values.add(expr.asStringLiteralExpr().getValue());
        } else if (expr.isNameExpr()) {
            // Handle direct name references: CONSTANT (resolved from the enclosing file if declared there)
            String name = expr.asNameExpr().getNameAsString();
            values.add(resolveConstant(expr, null, name).orElse(name));
        } else {
            // Fallback: use toString and clean up
            String raw = expr.toString();
            String cleaned = raw.replace(".class", "")
                    .replace("\"", "")
                    .replace("{", "")
                    .replace("}", "")
                    .trim();
            if (!cleaned.isEmpty()) {
                values.add(cleaned);
            }
        }
    }

    /**
     * The string value of a constant declared in the same compilation unit as {@code at}:
     * a field named {@code field} with a string-literal initializer, in the type named
     * {@code typeName} (simple or qualified; null = any type in the file).
     */
    private java.util.Optional<String> resolveConstant(com.github.javaparser.ast.Node at, String typeName, String field) {
        String simpleType = typeName == null ? null : typeName.substring(typeName.lastIndexOf('.') + 1);
        return at.findCompilationUnit().flatMap(cu -> cu.findAll(TypeDeclaration.class).stream()
            .filter(t -> simpleType == null || t.getNameAsString().equals(simpleType))
            .flatMap(t -> ((TypeDeclaration<?>) t).getFields().stream())
            .flatMap(f -> f.getVariables().stream())
            .filter(v -> v.getNameAsString().equals(field))
            .map(v -> v.getInitializer().filter(Expression::isStringLiteralExpr)
                .map(i -> i.asStringLiteralExpr().getValue()).orElse(null))
            .filter(java.util.Objects::nonNull)
            .findFirst());
    }

    /**
     * Clean up a class name by removing package qualifiers if present.
     */
    private String cleanClassName(String className) {
        // Remove .class suffix if present
        String clean = className.replace(".class", "");
        // Keep the simple name for readability, but we could keep full name
        return clean;
    }
}
