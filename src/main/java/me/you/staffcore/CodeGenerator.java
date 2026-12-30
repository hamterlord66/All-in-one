package me.you.staffcore;

import java.security.SecureRandom;

final class CodeGenerator {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] AUTH_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    private CodeGenerator() {
    }

    static String confirmationCode() {
        return Integer.toString(RANDOM.nextInt(900_000) + 100_000);
    }

    static String authorizationCode() {
        StringBuilder code = new StringBuilder(9);
        for (int i = 0; i < 8; i++) {
            if (i == 4) {
                code.append('-');
            }
            code.append(AUTH_CHARS[RANDOM.nextInt(AUTH_CHARS.length)]);
        }
        return code.toString();
    }
}
