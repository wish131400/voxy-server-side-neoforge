package dev.xantha.vss.client.prediction;

import static org.lwjgl.opengl.GL43C.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Render-thread only. A single outstanding fence bounds GPU queue depth. */
final class GpuTerrainKernel implements AutoCloseable {
    static final int DEFER = -2147483646;
    static final int SIDE = 10, AREA = SIDE * SIDE, MAX_GRIDS = 32;
    static final int REGION = 16;
    private final int side, maxGrids;
    private final int[] buffers = new int[4];
    private int program, length;
    private boolean linked;
    private long fence;
    private final int[] timers = new int[2];
    long elapsedMicros;

    GpuTerrainKernel(GpuDensityPlan plan) throws IOException {
        this(plan, false);
    }

    GpuTerrainKernel(GpuDensityPlan plan, boolean display) throws IOException {
        this(display ? REGION : SIDE, plan.code(),plan.table(),GpuVerticalShader.source(plan.code(), display));
    }

    GpuTerrainKernel(long seed) throws IOException {
        this(GpuPlantQueue.SIDE, new int[]{(int)seed,(int)(seed>>>32)},new int[]{0},null);
    }

    private GpuTerrainKernel(int side, int[] code, int[] table, GpuVerticalShader.Source functions) throws IOException {
        this.side = side;
        maxGrids = functions == null ? 1 : MAX_GRIDS;
        String resource = functions == null ? "plant_candidates.comp" : "terrain_preview.comp";
        int previous = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        try (var in = GpuTerrainKernel.class.getResourceAsStream("/assets/vss/shaders/"+resource)) {
            if (in == null) throw new IOException("missing "+resource);
            String source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (side == REGION) source = source.replace("#version 430 core", "#version 430 core\n#define LANES " + functions.lanes());
            glShaderSource(shader, functions == null ? source : source.replace("// VERTICAL", functions.vertical())
                    .replace("// INTERPOLATION", functions.interpolation()));
            glCompileShader(shader);
            program = glCreateProgram();
            glAttachShader(program, shader);
            glLinkProgram(program);
            glGenQueries(timers);
            glGenBuffers(buffers);
            for (int i = 0; i < 4; i++) {
                bind(i);
                if (i < 2) glBufferData(GL_SHADER_STORAGE_BUFFER, i == 0 ? code : table, GL_STATIC_DRAW);
                else glBufferData(GL_SHADER_STORAGE_BUFFER, 4L * maxGrids * (i == 2 ? 4 : side * side),
                        i == 2 ? GL_STREAM_DRAW : GL_STREAM_READ);
                if (glGetBufferParameteri(GL_SHADER_STORAGE_BUFFER, GL_BUFFER_SIZE) <= 0)
                    throw new IOException("GPU buffer allocation");
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            close();
            throw e;
        } finally {
            glDeleteShader(shader);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, previous);
        }
    }

    boolean ready() throws IOException {
        if (linked) return true;
        var caps = org.lwjgl.opengl.GL.getCapabilities();
        if ((caps.GL_ARB_parallel_shader_compile || caps.GL_KHR_parallel_shader_compile)
                && glGetProgrami(program, org.lwjgl.opengl.ARBParallelShaderCompile.GL_COMPLETION_STATUS_ARB) == 0)
            return false;
        if (glGetProgrami(program, GL_LINK_STATUS) == 0) throw new IOException(glGetProgramInfoLog(program));
        return linked = true;
    }

    private void bind(int i) { glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[i]); }

    void submit(int[] grids) { submit(grids,null); }

    void submit(int[] grids,PredictionDecorationRange range) {
        if ((range != null) != (side == GpuPlantQueue.SIDE)) throw new IllegalArgumentException("range");
        if (!linked || fence != 0 || grids.length < 4 || grids.length % 4 != 0 || grids.length > maxGrids * 4)
            throw new IllegalStateException("invalid terrain dispatch");
        for (int i = 3; i < grids.length; i += 4)
            if (grids[i] != side) throw new IllegalArgumentException("grid size");
        int previous = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int current = glGetInteger(GL_CURRENT_PROGRAM);
        int[] ids = new int[4];
        long[] offsets = new long[4], sizes = new long[4];
        for (int i = 0; i < 4; i++) {
            ids[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
            offsets[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, i);
            sizes[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, i);
        }
        try {
            bind(2);
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, grids);
            for (int i = 0; i < 4; i++) glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, buffers[i]);
            glUseProgram(program);
            if (range != null) glUniform3i(glGetUniformLocation(program,"window"),range.centerX(),range.centerZ(),range.radius());
            length = grids.length / 4 * side * side;
            glQueryCounter(timers[0], GL_TIMESTAMP);
            glDispatchCompute((side*side+31)/32, grids.length/4, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            glQueryCounter(timers[1], GL_TIMESTAMP);
            fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fence == 0) throw new IllegalStateException("terrain fence");
        } finally {
            glUseProgram(current);
            for (int i = 0; i < 4; i++) {
                if (ids[i] != 0 && sizes[i] > 0)
                    glBindBufferRange(GL_SHADER_STORAGE_BUFFER, i, ids[i], offsets[i], sizes[i]);
                else glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, ids[i]);
            }
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, previous);
        }
    }

    int[] poll() {
        if (fence == 0) return null;
        int result = glClientWaitSync(fence, 0, 0L);
        if (result == GL_TIMEOUT_EXPIRED) return null;
        if (result == GL_WAIT_FAILED) throw new IllegalStateException("terrain fence wait");
        if (glGetQueryObjecti(timers[1], GL_QUERY_RESULT_AVAILABLE) == 0) return null;
        elapsedMicros = Math.max(0, glGetQueryObjecti64(timers[1], GL_QUERY_RESULT)
                - glGetQueryObjecti64(timers[0], GL_QUERY_RESULT)) / 1000;
        glDeleteSync(fence);
        fence = 0;
        int previous = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            int[] out = new int[length];
            bind(3);
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, out);
            return out;
        } finally {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, previous);
        }
    }

    public void close() {
        if (fence != 0) glDeleteSync(fence);
        fence = 0;
        if (program != 0) glDeleteProgram(program);
        program = 0;
        glDeleteQueries(timers);
        java.util.Arrays.fill(timers, 0);
        glDeleteBuffers(buffers);
        java.util.Arrays.fill(buffers, 0);
    }
}
