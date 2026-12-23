package dev.schniti.lodseedgen.gpu;

import dev.schniti.lodseedgen.LodSeedGenClient;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL46;
import org.lwjgl.opengl.KHRDebug;
import org.lwjgl.opengl.NVMeshShader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads GLSL 460 shader resources, expands local #include directives, supports custom
 * DensityFunction GLSL injection, and fails fast with full driver diagnostics on compile/link errors.
 */
public final class ShaderCompiler {
    private static final String SHADER_ROOT = "/assets/lodseedgen/shaders/";
    private static final Pattern INCLUDE_PATTERN = Pattern.compile("^\\s*#include\\s+\"([^\"]+)\"\\s*$", Pattern.MULTILINE);

    private ShaderCompiler() {}

    public static void enableDebugOutputIfSupported(boolean supported) {
        if (!supported) {
            return;
        }
        GL46.glEnable(KHRDebug.GL_DEBUG_OUTPUT);
        GL46.glEnable(KHRDebug.GL_DEBUG_OUTPUT_SYNCHRONOUS);
        KHRDebug.glDebugMessageCallback((source, type, id, severity, length, message, userParam) -> {
            if (severity == KHRDebug.GL_DEBUG_SEVERITY_HIGH || severity == KHRDebug.GL_DEBUG_SEVERITY_MEDIUM) {
                LodSeedGenClient.LOGGER.warn("[GL_KHR_debug] severity={} type={} id={} msg={}",
                        severity, type, id, org.lwjgl.opengl.GLDebugMessageCallback.getMessage(length, message));
            }
        }, 0L);
    }

    public static int compileComputeProgram(String resourceName) {
        return compileComputeProgram(resourceName, null);
    }

    public static int compileComputeProgram(String resourceName, String customDensityGlsl) {
        String source = loadWithIncludes(resourceName, new HashSet<>());
        if (customDensityGlsl != null && !customDensityGlsl.isBlank()) {
            source = source.replace("// //CUSTOM_DENSITY_FUNCTION", customDensityGlsl);
        }
        int cs = compileShader(GL43.GL_COMPUTE_SHADER, source, resourceName);
        int program = GL46.glCreateProgram();
        GL46.glAttachShader(program, cs);
        linkAndValidate(program, resourceName);
        GL46.glDeleteShader(cs);
        return program;
    }

    public static int compileGraphicsProgram(String vertexName, String fragmentName) {
        String vsSrc = loadWithIncludes(vertexName, new HashSet<>());
        String fsSrc = loadWithIncludes(fragmentName, new HashSet<>());
        int vs = compileShader(GL46.GL_VERTEX_SHADER, vsSrc, vertexName);
        int fs = compileShader(GL46.GL_FRAGMENT_SHADER, fsSrc, fragmentName);
        int program = GL46.glCreateProgram();
        GL46.glAttachShader(program, vs);
        GL46.glAttachShader(program, fs);
        linkAndValidate(program, vertexName + " + " + fragmentName);
        GL46.glDeleteShader(vs);
        GL46.glDeleteShader(fs);
        return program;
    }

    public static int compileMeshProgram(String meshName, String fragmentName) {
        String msSrc = loadWithIncludes(meshName, new HashSet<>());
        String fsSrc = loadWithIncludes(fragmentName, new HashSet<>());
        int ms = compileShader(NVMeshShader.GL_MESH_SHADER_NV, msSrc, meshName);
        int fs = compileShader(GL46.GL_FRAGMENT_SHADER, fsSrc, fragmentName);
        int program = GL46.glCreateProgram();
        GL46.glAttachShader(program, ms);
        GL46.glAttachShader(program, fs);
        linkAndValidate(program, meshName + " + " + fragmentName);
        GL46.glDeleteShader(ms);
        GL46.glDeleteShader(fs);
        return program;
    }

    public static String loadWithIncludes(String resourceName, Set<String> visited) {
        if (!visited.add(resourceName)) {
            return "";
        }
        String raw = readResource(SHADER_ROOT + resourceName);
        Matcher matcher = INCLUDE_PATTERN.matcher(raw);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String inc = matcher.group(1);
            String expanded = loadWithIncludes(inc, visited);
            matcher.appendReplacement(out, Matcher.quoteReplacement(expanded));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static int compileShader(int type, String source, String label) {
        int shader = GL46.glCreateShader(type);
        GL46.glShaderSource(shader, source);
        GL46.glCompileShader(shader);
        if (GL46.glGetShaderi(shader, GL46.GL_COMPILE_STATUS) == GL46.GL_FALSE) {
            String log = GL46.glGetShaderInfoLog(shader);
            StringBuilder ctx = new StringBuilder();
            try {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("0\\((\\d+)\\)").matcher(log);
                String[] lines = source.split("\n", -1);
                if (m.find()) {
                    int errLine = Integer.parseInt(m.group(1));
                    for (int ln = Math.max(1, errLine - 3); ln <= Math.min(lines.length, errLine + 3); ln++) {
                        ctx.append("\n  L").append(ln).append(": ").append(lines[ln - 1]);
                    }
                }
            } catch (Throwable ignored) {}
            GL46.glDeleteShader(shader);
            throw new IllegalStateException("GLSL compile failed for " + label + ":\n" + log + ctx);
        }
        return shader;
    }

    private static void linkAndValidate(int program, String label) {
        GL46.glLinkProgram(program);
        if (GL46.glGetProgrami(program, GL46.GL_LINK_STATUS) == GL46.GL_FALSE) {
            String log = GL46.glGetProgramInfoLog(program);
            GL46.glDeleteProgram(program);
            throw new IllegalStateException("GLSL link failed for " + label + ":\n" + log);
        }
    }

    private static String readResource(String path) {
        try (InputStream in = ShaderCompiler.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Shader resource not found: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Error reading shader resource: " + path, e);
        }
    }
}
