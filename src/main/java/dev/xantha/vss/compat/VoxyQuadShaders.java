package dev.xantha.vss.compat;

/** Both MDIC stages must recognize the same address convention before any upload is packed. */
public final class VoxyQuadShaders {
    private VoxyQuadShaders() { }
    private static final ThreadLocal<Integer> READY = ThreadLocal.withInitial(() -> 0);
    private static final String STORE = "positionBuffer[drawId] = extractRawPos(meta);";
    private static final String POSITION = "uvec2 pos = positionBuffer[gl_BaseInstance];";
    private static final String READ = "quadData[uint(gl_VertexID)>>2]";

    public static boolean takeReady() {
        boolean ok = READY.get() == 3;
        READY.remove();
        return ok;
    }

    public static String patch(String path, String source) {
        if (source == null || path == null || Boolean.getBoolean("vss.disableQuadCompression")) return source;
        if (path.endsWith("lod/gl46/cmdgen.comp")) {
            READY.remove();
            if (!unique(source, STORE) || !source.contains("uint ptr = extractQuadStart(meta);")
                    || !source.contains("return meta.a.w;") || !source.contains("return section.a.xy;")) return source;
            // A raw section always starts at an even word boundary. LOD 15 is not a renderable level.
            READY.set(1);
            return source.replace(STORE, "positionBuffer[drawId] = (ptr & 1u) != 0u ? uvec2(0xffffffffu, ptr) : extractRawPos(meta);");
        }
        if (!path.endsWith("lod/gl46/quads3.vert")) return source;
        // Some ports pass the draw position directly to setupQuad. Materialize the same local first.
        String inline = "setupQuad(quad, " + READ + ", positionBuffer[gl_BaseInstance],";
        if (!source.contains(POSITION) && unique(source, inline) && unique(source, READ)
                && source.contains("Quad quadData[];") && unique(source, "void main()"))
            source = source.replace(inline, POSITION + "\n    setupQuad(quad, " + READ + ", pos,");
        if (!unique(source, POSITION) || !unique(source, READ)
                || !source.contains("Quad quadData[];") || !unique(source, "void main()")) return source;
        String condition = source.contains("#ifdef QUAD_DATA_USE_64_BIT") ? "QUAD_DATA_USE_64_BIT" : "GL_ARB_gpu_shader_int64";
        READY.set(READY.get() | 2);
        return source.replace("void main()", DECODER.replace("VSS_INT64", condition) + "\nvoid main()")
                .replace(POSITION, POSITION + "\n    Quad vssQuad = vssReadQuad(uint(gl_VertexID) >> 2, pos);")
                .replace(READ, "vssQuad");
    }

    private static boolean unique(String text, String key) {
        return text.indexOf(key) >= 0 && text.indexOf(key) == text.lastIndexOf(key);
    }

    private static final String DECODER = """
            uvec2 vssWord(uint index) {
                Quad word = quadData[index];
            #ifdef VSS_INT64
                return uvec2(uint(word), uint(word >> 32));
            #else
                return uvec2(word);
            #endif
            }
            Quad vssReadQuad(uint index, inout uvec2 pos) {
                if (pos.x != 0xffffffffu) return quadData[index];
                uint base = pos.y - 1u;
                uint localIndex = index - pos.y;
                pos = vssWord(base);
                uint page = localIndex >> 8;
                uint desc = vssWord(base + 1u + (page >> 1))[page & 1u];
                uint dataStart = base + (desc & 0x00ffffffu);
                uint distanceToPalette = desc >> 24;
                uint slot = localIndex & 255u;
                if (distanceToPalette == 0u) return quadData[dataStart + slot];
                uint rec = vssWord(dataStart + (slot >> 1))[slot & 1u];
                uvec2 bits = vssWord(dataStart + distanceToPalette + (rec >> 26));
                bits.x |= rec & 0x03ffffffu;
            #ifdef VSS_INT64
                return (uint64_t(bits.y) << 32) | uint64_t(bits.x);
            #else
                return ivec2(bits);
            #endif
            }
            """;
}
