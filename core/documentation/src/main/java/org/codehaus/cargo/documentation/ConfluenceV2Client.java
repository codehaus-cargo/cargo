/*
 * ========================================================================
 *
 * Codehaus Cargo, copyright 2004-2011 Vincent Massol, 2012-2026 Ali Tokmen.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * ========================================================================
 */
package org.codehaus.cargo.documentation;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight client for updating Confluence Cloud pages via REST API v2.
 */
public class ConfluenceV2Client
{
    /**
     * Confluence REST API v2 base URL (without trailing slash).
     */
    private final String baseUrl;

    /**
     * Confluence space key (e.g., {@code CARGO}).
     */
    private final String spaceKey;

    /**
     * Pre-encoded HTTP Basic authentication header value.
     */
    private final String authHeader;

    /**
     * Lazily resolved numeric Confluence space ID.
     */
    private String cachedSpaceId = null;

    /**
     * Creates a new Confluence REST API v2 client scoped to a single space.
     * @param wikiBaseUrl Base Confluence wiki URL (e.g.,
     * {@code https://codehaus-cargo.atlassian.net/wiki/}).
     * @param spaceKey Confluence space key (e.g., {@code CARGO}).
     * @param username Atlassian account email address.
     * @param apiToken Atlassian API token.
     */
    public ConfluenceV2Client(
        String wikiBaseUrl, String spaceKey, String username, String apiToken)
    {
        this.baseUrl = wikiBaseUrl.replaceAll("/+$", "") + "/api/v2";
        this.spaceKey = spaceKey;
        String raw = username + ":" + apiToken;
        this.authHeader = "Basic " + Base64.getEncoder().encodeToString(
            raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Updates an existing Confluence page in the configured space by title.
     * @param title Exact page title to look up and overwrite.
     * @param wikiMarkup Confluence wiki markup body content.
     * @throws Exception If the space, page, or HTTP update fails.
     */
    public void updateWikiPage(String title, String wikiMarkup) throws Exception
    {
        String spaceId = getSpaceId();
        String pageJson = sendRequest(
            "GET", "/spaces/" + spaceId + "/pages?title=" + encode(title), null);
        String pageId = findMatch(pageJson, "\"id\"\\s*:\\s*\"([^\"]+)\"");
        int nextVersion =
            Integer.parseInt(findMatch(pageJson, "\"number\"\\s*:\\s*(\\d+)")) + 1;
        putWikiPage(pageId, title, nextVersion, wikiMarkup);
    }

    /**
     * Updates an existing Confluence page by its numeric ID.
     * @param pageId Numeric Confluence page ID (e.g., {@code 491726}).
     * @param title Exact page title required by the v2 PUT payload.
     * @param wikiMarkup Confluence wiki markup body content.
     * @throws Exception If fetching the page version or updating the page fails.
     */
    public void updateWikiPageById(String pageId, String title, String wikiMarkup) throws Exception
    {
        String pageJson = sendRequest("GET", "/pages/" + pageId, null);
        int nextVersion =
            Integer.parseInt(findMatch(pageJson, "\"number\"\\s*:\\s*(\\d+)")) + 1;
        putWikiPage(pageId, title, nextVersion, wikiMarkup);
    }

    /**
     * Resolves and caches the numeric Confluence space ID for {@link #spaceKey}.
     * @return Numeric Confluence space ID.
     * @throws Exception If the space lookup request fails.
     */
    private synchronized String getSpaceId() throws Exception
    {
        if (cachedSpaceId == null)
        {
            String spaceJson = sendRequest("GET", "/spaces?keys=" + encode(spaceKey), null);
            cachedSpaceId = findMatch(spaceJson, "\"id\"\\s*:\\s*\"([^\"]+)\"");
        }
        return cachedSpaceId;
    }

    /**
     * Wraps legacy wiki markup in a storage macro and pushes it via HTTP PUT.
     * @param pageId Numeric Confluence page ID.
     * @param title Exact page title required by the v2 PUT payload.
     * @param nextVersion Incremented page version number.
     * @param wikiMarkup Confluence wiki markup body content.
     * @throws Exception If the HTTP PUT request fails or returns a non-2xx status.
     */
    private void putWikiPage(
        String pageId, String title, int nextVersion, String wikiMarkup) throws Exception
    {
        String cdataSafe = wikiMarkup.replace("]]>", "]]]]><![CDATA[>");
        String storageXhtml = "<ac:structured-macro ac:name=\"unmigrated-wiki-markup\">"
            + "<ac:plain-text-body><![CDATA[" + cdataSafe + "]]></ac:plain-text-body>"
            + "</ac:structured-macro>";

        String payload = String.format(
            "{\"id\":\"%s\",\"status\":\"current\",\"title\":\"%s\",\"version\":{\"number\":%d},"
            + "\"body\":{\"representation\":\"storage\",\"value\":\"%s\"}}",
            pageId, escapeJson(title), nextVersion, escapeJson(storageXhtml));

        sendRequest("PUT", "/pages/" + pageId, payload);
    }

    /**
     * Executes an authenticated HTTP request against the Confluence v2 API.
     * @param method HTTP method ({@code GET} or {@code PUT}).
     * @param path Relative API path starting with {@code /}.
     * @param jsonBody Optional JSON request body (for {@code PUT}), or {@code null}.
     * @return Response body text.
     * @throws Exception If the request fails or returns a non-2xx HTTP status.
     */
    private String sendRequest(String method, String path, String jsonBody) throws Exception
    {
        URL url = new URL(baseUrl + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setRequestProperty("Authorization", authHeader);
        conn.setRequestProperty("Accept", "application/json");

        if (jsonBody != null)
        {
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream())
            {
                out.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }

        int status = conn.getResponseCode();
        InputStream stream = (status / 100 == 2) ? conn.getInputStream() : conn.getErrorStream();
        String responseBody = readAll(stream);

        // Only accept various HTTP 2xx responses
        if (status / 100 != 2)
        {
            throw new IllegalStateException(
                "Confluence " + method + " failed (" + status + "): " + responseBody);
        }
        return responseBody;
    }

    /**
     * Reads an entire UTF-8 input stream into a string.
     * @param stream Input stream to read (may be {@code null}).
     * @return Stream contents as a string.
     * @throws Exception If reading fails.
     */
    private static String readAll(InputStream stream) throws Exception
    {
        if (stream == null)
        {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(stream, StandardCharsets.UTF_8)))
        {
            String line;
            while ((line = reader.readLine()) != null)
            {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Extracts the first capturing group matching {@code regex} from a JSON string.
     * @param input JSON text to search.
     * @param regex Regular expression with at least one capturing group.
     * @return Extracted group value.
     */
    private static String findMatch(String input, String regex)
    {
        Matcher m = Pattern.compile(regex).matcher(input);
        if (!m.find())
        {
            throw new IllegalStateException("Pattern not found in response: " + regex);
        }
        return m.group(1);
    }

    /**
     * URL-encodes a query parameter using UTF-8.
     * @param s Raw parameter value.
     * @return URL-encoded string.
     * @throws UnsupportedEncodingException If UTF-8 is not supported.
     */
    private static String encode(String s) throws UnsupportedEncodingException
    {
        return URLEncoder.encode(s, StandardCharsets.UTF_8.name());
    }

    /**
     * Escapes special characters for embedding inside a JSON string literal.
     * @param s Unescaped string.
     * @return JSON-safe escaped string.
     */
    private static String escapeJson(String s)
    {
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t");
    }
}
