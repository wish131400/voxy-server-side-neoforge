package dev.xantha.vss.common;

/** Shared file name for prediction and stable server storage. */
public final class ServerEndpoint {
    private static final int MAX_ENDPOINT_SUFFIX_LENGTH = 160;

    private ServerEndpoint() {}

    public static String sanitize(String address) {
        String normalized = address == null ? null : address.trim();
        if (normalized == null) {
            return null;
        }
        normalized = normalized.replace("[", "").replace("]", "");
        StringBuilder safe = new StringBuilder(Math.min(normalized.length(), MAX_ENDPOINT_SUFFIX_LENGTH));
        for (int index = 0; index < normalized.length() && safe.length() < MAX_ENDPOINT_SUFFIX_LENGTH; index++) {
            char character = normalized.charAt(index);
            if ((character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9')
                    || character == '.'
                    || character == '-'
                    || character == '_') {
                safe.append(character);
            } else {
                safe.append('_');
            }
        }
        return safe.isEmpty() ? null : safe.toString();
    }
}
