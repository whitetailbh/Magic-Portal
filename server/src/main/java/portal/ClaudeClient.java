package portal;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;

/** One shared Anthropic client; it reads ANTHROPIC_API_KEY or an `ant auth login` profile from the environment. */
final class ClaudeClient {
    static final String MODEL = "claude-opus-5-5";
    private static volatile AnthropicClient client;

    static AnthropicClient get() {
        if (client == null) {
            synchronized (ClaudeClient.class) {
                if (client == null) client = AnthropicOkHttpClient.fromEnv();
            }
        }
        return client;
    }

    static String friendlyError(Exception e) {
        String m = String.valueOf(e.getMessage());
        String l = m.toLowerCase(java.util.Locale.ROOT);
        if (l.contains("api key") || l.contains("auth") || l.contains("401"))
            return "Claude features need Anthropic API credentials: run `ant auth login` or set ANTHROPIC_API_KEY before starting the server. (" + m + ")";
        return m;
    }
}
