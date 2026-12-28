package dev.xantha.vss.client.prediction;

import java.util.ArrayList;

/** Specialize the small, frequently executed Y-dependent tail. Only numeric
 * operands and opcodes from the validated plan are emitted. */
final class GpuVerticalShader {
    private GpuVerticalShader() {}

    record Source(String vertical, String interpolation, int lanes) {}

    static Source source(int[] plan, boolean display) {
        var tail = new StringBuilder();
        boolean[] needed = new boolean[plan[7]];
        needed[plan[3]] = display;
        // Walk back only to interpolators. Nonlinear operations above them
        // must be replayed per block, including the noodle cave selector.
        for (int i = plan[6]-8; display && i >= plan[4]; i -= 8) {
            if (!needed[plan[i]]) continue;
            int op = plan[i+1];
            if (op == 24) continue;
            if (op < 2 || op > 13) throw new IllegalArgumentException("unsupported Cell density tail");
            needed[plan[i+2]] = true;
            if (op >= 9) needed[plan[i+3]] = true;
            if (op == 13) needed[plan[i+4]] = true;
        }
        int lanes = 0;
        var body = new StringBuilder();
        var noises = new ArrayList<Integer>();
        boolean[] vertical = new boolean[plan[7]];
        for (int i = plan[4]; i < plan[6]; i += 8) {
            int dst = plan[i], op = plan[i+1];
            if (i == plan[5]) body.append("if (initial) return ").append(ref(vertical,plan[2])).append(";\n");
            if (op == 15 || op == 19 || op == 14) throw new IllegalArgumentException("unsupported vertical dependency");
            int a = plan[i+2], b = plan[i+3], c = plan[i+4], d = plan[i+5];
            String x = op == 1 || op == 18 || op == 23 ? "" : ref(vertical,a);
            String y = op >= 9 && op <= 13 ? ref(vertical,b) : "";
            String expression = switch (op) {
                case 1 -> "lerp("+f(c)+","+f(d)+",clamp((float(pos.y)-("+f(a)+"))/("+f(b)+"-("+f(a)+")),0.0,1.0))";
                case 2 -> "clamp("+x+","+f(b)+","+f(c)+")";
                case 3 -> "abs("+x+")";
                case 4 -> x+"*"+x;
                case 5 -> x+"*"+x+"*"+x;
                case 6 -> "max("+x+","+x+"*.5)";
                case 7 -> "max("+x+","+x+"*.25)";
                case 8 -> "squeeze("+x+")";
                case 9 -> x+"+"+y;
                case 10 -> x+"*"+y;
                case 11 -> "min("+x+","+y+")";
                case 12 -> "max("+x+","+y+")";
                case 13 -> "("+x+">="+f(d)+" && "+x+"<"+f(plan[i+6])+" ? "+y+" : "+ref(vertical,c)+")";
                case 18, 23 -> {
                    if (i < plan[5]) throw new IllegalArgumentException("vertical noise in estimate");
                    noises.add(i);
                    yield "samples["+(noises.size()-1)+"]";
                }
                case 24 -> x;
                case 20, 21 -> "weird("+op+","+i+","+x+",pos)";
                default -> throw new IllegalArgumentException("unsupported vertical opcode " + op);
            };
            if (needed[dst]) {
                String value = expression;
                if (op == 24) {
                    if (lanes >= 16) throw new IllegalArgumentException("too many Cell interpolators");
                    body.append("lowKnot[").append(lanes).append("]=").append(x).append(";\n");
                    value = "lerp(lowKnot["+lanes+"],highKnot["+lanes+"],t)";
                    lanes++;
                }
                tail.append("float v").append(dst).append('=').append(value).append(";\n");
            }
            vertical[dst] = true;
            body.append("float v").append(dst).append('=').append(expression).append(";\n");
        }
        int n = noises.size();
        if (n < 1 || n > 48 || plan[6]-plan[4] > 2048) throw new IllegalArgumentException("vertical budget");
        String indices = String.join(",", noises.stream().map(String::valueOf).toList());
        if (display && lanes == 0) throw new IllegalArgumentException("no Cell interpolators");
        tail.append("return ").append(ref(vertical,plan[3])).append(";\n");
        String verticalSource = "const int offsets["+n+"]=int[]("+indices+");\nfloat samples["+n+"];\n"
                + "if (!initial) for (int j=0; j<"+n+"; j++) { int k=offsets[j]; "
                + "samples[j]=sampleNoise(code[k+1],code[k+2],pos,vec3(0)); }\n"
                + body + "return " + ref(vertical,plan[3]) + ";\n";
        return new Source(verticalSource, tail.toString(), lanes);
    }

    private static String ref(boolean[] vertical, int i) { return vertical[i] ? "v"+i : "reg["+i+"]"; }
    private static String f(int bits) { return Float.toString(Float.intBitsToFloat(bits)); }
}
