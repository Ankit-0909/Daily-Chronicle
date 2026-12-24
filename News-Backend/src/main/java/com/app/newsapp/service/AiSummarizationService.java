package com.app.newsapp.service;

import com.app.newsapp.model.Article;
import com.app.newsapp.repository.ArticleRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AiSummarizationService {

    @Autowired
    private ArticleRepository articleRepository;

    @Value("${groq.api.key}")
    private String apiKey;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final String MODEL = "openai/gpt-oss-120b";


    private static final long MIN_GAP_MS = 7000;
    private static final int MAX_RETRIES = 3;
    private static final Pattern RETRY_HINT = Pattern.compile("try again in ([0-9.]+)s");

    private final ReentrantLock throttle = new ReentrantLock(true); //  FIFO use kiya maine
    private long lastCallAt = 0;
    private volatile long dailyBlockedUntil = 0;

    private void waitForSlot() throws InterruptedException {
        throttle.lock();
        try {
            long wait = MIN_GAP_MS - (System.currentTimeMillis() - lastCallAt);
            if (wait > 0) Thread.sleep(wait);
            lastCallAt = System.currentTimeMillis();
        } finally {
            throttle.unlock();
        }
    }

    @Async("summaryExecutor")
    public void generateAndSaveSummary(Article article) {
        if (article.getOriginalContent() == null || article.getOriginalContent().trim().isEmpty() || article.getOriginalContent().length() < 10) {
            return;
        }

        try {
            String urlStr = "https://api.groq.com/openai/v1/chat/completions";

            String cleanContent = article.getOriginalContent().replaceAll("<[^>]*>", "").trim();
            if (cleanContent.length() > 1000) {
                cleanContent = cleanContent.substring(0, 1000);
            }

            Map<String, Object> systemMessage = Map.of(
                    "role", "system",
                    "content", "You are a precise tech editor. Summarize the text into exactly 3 short bullet points."
            );

            Map<String, Object> userMessage = Map.of(
                    "role", "user",
                    "content", cleanContent
            );

            Map<String, Object> payloadMap = Map.of(
                    "model", MODEL,
                    "messages", List.of(systemMessage, userMessage),
                    "reasoning_effort", "low",
                    "max_completion_tokens", 400
            );

            String jsonPayload = objectMapper.writeValueAsString(payloadMap);

            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {

                if (System.currentTimeMillis() < dailyBlockedUntil) {
                    System.err.println("Groq daily limit hit, skipping ID " + article.getId());
                    return;
                }

                waitForSlot();

                HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(30_000);
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; utf-8");
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
                conn.setDoOutput(true);

                try (OutputStream os = conn.getOutputStream()) {
                    byte[] input = jsonPayload.getBytes(StandardCharsets.UTF_8);
                    os.write(input, 0, input.length);
                }

                int code = conn.getResponseCode();

                if (code == 200) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        StringBuilder response = new StringBuilder();
                        String responseLine;
                        while ((responseLine = br.readLine()) != null) {
                            response.append(responseLine.trim());
                        }

                        Map responseMap = objectMapper.readValue(response.toString(), Map.class);
                        List<?> choices = (List<?>) responseMap.get("choices");
                        if (choices != null && !choices.isEmpty()) {
                            Map<?, ?> firstChoice = (Map<?, ?>) choices.get(0);
                            Map<?, ?> message = (Map<?, ?>) firstChoice.get("message");
                            String summary = (String) message.get("content");

                            if (summary != null && !summary.isBlank()) {
                                articleRepository.updateAiSummary(article.getId(), summary);
                                System.out.println("Groq Summary Generated & Saved for ID [" + article.getId() + "]");
                            }
                        }
                    }
                    return;
                }


                String err = "";
                if (conn.getErrorStream() != null) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getErrorStream(), StandardCharsets.UTF_8))) {
                        StringBuilder errorResponse = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) {
                            errorResponse.append(line.trim());
                        }
                        err = errorResponse.toString();
                    }
                }

                if (code == 429) {

                    if (err.contains("per day") || err.contains("(RPD)") || err.contains("tokens per day")) {
                        dailyBlockedUntil = System.currentTimeMillis() + 3_600_000;
                        System.err.println("Groq daily cap hit. ID " + article.getId() + " left without summary (backfill later)");
                        return;
                    }
                    if (attempt < MAX_RETRIES) {
                        long sleepMs = 8000;
                        Matcher m = RETRY_HINT.matcher(err);
                        if (m.find()) sleepMs = (long) (Double.parseDouble(m.group(1)) * 1000) + 1000;
                        System.err.println("Groq 429 for ID " + article.getId() + ", retry " + attempt + " in " + sleepMs + "ms");
                        Thread.sleep(sleepMs);
                        continue;
                    }
                }

                System.err.println("Groq Error Code: " + code + " for ID " + article.getId() + " | Details: " + err);
                return;
            }

        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("Groq API Error for Article ID " + article.getId() + ": " + e.getMessage());
        }
    }
}