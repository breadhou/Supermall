<#
Observe sampled completion through result GETs only. Keep inputs/output in the
current run's ignored directory. StopFile means the JTL producer has stopped;
the complete on-disk tail is consumed before intake closes. Stdout is a small,
credential-free JSON collection summary; exit 2 means collection/input failure.
#>
param(
    [Parameter(Mandatory)][string]$BaseUrl,
    [Parameter(Mandatory)][string]$ItemId,
    [Parameter(Mandatory)][string]$TokenPathFile,
    [Parameter(Mandatory)][string]$JtlFile,
    [Parameter(Mandatory)][string]$OutputFile,
    [Parameter(Mandatory)][string]$StopFile,
    [int]$SampleEvery = 50,
    [int]$PollIntervalMilliseconds = 500,
    [double]$ObservationTimeoutSeconds = 180
)
$ErrorActionPreference = 'Stop'

# Platform streams/decoder preserve byte and CSV state across temporary EOFs.
# The parser holds only one record plus one 64 KiB read batch, not JTL history.
Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Collections.Generic;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Threading;
using System.Threading.Tasks;

public sealed class SeckillCsvTail : IDisposable {
    readonly FileStream stream;
    readonly Decoder decoder = new UTF8Encoding(false, true).GetDecoder();
    readonly byte[] bytes = new byte[65536];
    readonly char[] chars = new char[65538];
    readonly List<string> fields = new List<string>();
    readonly StringBuilder field = new StringBuilder();
    int state; // 0 field start, 1 bare, 2 quoted, 3 after closing quote
    int recordSize;
    bool first = true, skipLf, finished;
    long? end;
    public long BytesRead { get; private set; }
    public long ReadPasses { get; private set; }
    public bool Finished { get { return finished; } }
    public SeckillCsvTail(string path) {
        stream = new FileStream(path, FileMode.Open, FileAccess.Read,
            FileShare.ReadWrite | FileShare.Delete, 65536, FileOptions.SequentialScan);
    }
    void Field() { fields.Add(field.ToString()); field.Clear(); state = 0; }
    void Row(List<string[]> rows) {
        Field(); rows.Add(fields.ToArray()); fields.Clear(); recordSize = 0;
    }
    void Parse(char c, List<string[]> rows) {
        if (first) { first = false; if (c == '\uFEFF') return; }
        if (skipLf) { skipLf = false; if (c == '\n') return; }
        if (++recordSize > 1048576) throw new InvalidDataException();
        if (state == 2) {
            if (c == '"') state = 3; else field.Append(c);
            return;
        }
        if (state == 3 && c == '"') { field.Append(c); state = 2; return; }
        if (c == ',') { Field(); return; }
        if (c == '\r' || c == '\n') { Row(rows); skipLf = c == '\r'; return; }
        if (state == 3) throw new InvalidDataException();
        if (c == '"') {
            if (state != 0) throw new InvalidDataException();
            state = 2; return;
        }
        field.Append(c); state = 1;
    }
    public List<string[]> Read(bool stop) {
        var rows = new List<string[]>();
        if (finished) return rows;
        if (stop && !end.HasValue) end = stream.Length;
        if (stream.Length < stream.Position) throw new InvalidDataException();
        long remaining = (end ?? stream.Length) - stream.Position;
        int count = stream.Read(bytes, 0, (int)Math.Min(bytes.Length, Math.Max(0, remaining)));
        BytesRead += count; ReadPasses++;
        bool flush = end.HasValue && stream.Position >= end.Value;
        int length = decoder.GetChars(bytes, 0, count, chars, 0, flush);
        for (int i = 0; i < length; i++) Parse(chars[i], rows);
        if (flush) {
            if (state == 2) throw new InvalidDataException();
            if (recordSize > 0) Row(rows);
            finished = true;
        }
        return rows;
    }
    public void Dispose() { stream.Dispose(); }
}

public sealed class SeckillResultObserver {
    sealed class Identity { public string Token, User; }
    sealed class Sample {
        public long Ordinal, Start, Read, Due, Next;
        public string Path, User, Token;
        public Task<Query> Flight;
        public CancellationTokenSource Cancel;
    }
    sealed class Query { public string Status, Error; public long At; }
    readonly Dictionary<string, Identity> mapping = new Dictionary<string, Identity>(StringComparer.Ordinal);
    readonly HashSet<string> used = new HashSet<string>(StringComparer.Ordinal);
    readonly List<Sample> pending = new List<Sample>();
    long ordinal, queryCount, queryErrors, sampleCount, unresolvedCount, entryFailedCount, inputErrors;
    long terminalCount, maxPollDelayMs;
    SeckillCsvTail tail;
    StreamWriter output;
    HttpClient client;
    Uri origin, resultUri;
    string item;
    int every, interval;
    long timeout;
    string[] header;
    Dictionary<string, int> columns;
    static long Now() { return DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(); }
    static string Csv(string value) { return "\"" + (value ?? "").Replace("\"", "\"\"") + "\""; }
    void Write(Sample sample, string status, long at, string error) {
        string visible = status == "SUCCESS" || status == "FAILED" ? (at - sample.Start).ToString() : "";
        output.WriteLine(string.Join(",", new string[] {
            sample.Ordinal.ToString(), Csv(sample.Path), Csv(sample.User), sample.Start.ToString(),
            sample.Read.ToString(), at.ToString(), status, visible,
            (sample.Read - sample.Start).ToString(), Csv(error)
        }));
        if (status == "UNRESOLVED") unresolvedCount++;
        else if (status == "ENTRY_FAILED") entryFailedCount++;
        else terminalCount++;
    }
    void LoadMapping(string path) {
        using (var reader = new SeckillCsvTail(path)) {
            bool first = true; int tokenColumn = -1, pathColumn = -1, width = 0;
            while (!reader.Finished) foreach (var row in reader.Read(true)) {
                if (first) {
                    first = false; width = row.Length;
                    for (int i = 0; i < width; i++) {
                        if (row[i] == "token") { if (tokenColumn >= 0) throw new InvalidDataException(); tokenColumn = i; }
                        if (row[i] == "path") { if (pathColumn >= 0) throw new InvalidDataException(); pathColumn = i; }
                    }
                    if (tokenColumn < 0 || pathColumn < 0) throw new InvalidDataException();
                    continue;
                }
                if (row.Length != width) throw new InvalidDataException();
                string raw = row[tokenColumn], key = row[pathColumn];
                string[] jwt = raw.Split('.');
                if (jwt.Length != 3 || key.Length == 0 || mapping.ContainsKey(key)) throw new InvalidDataException();
                string payload = jwt[1].Replace('-', '+').Replace('_', '/');
                payload = payload.PadRight((payload.Length + 3) / 4 * 4, '=');
                using (var json = JsonDocument.Parse(Convert.FromBase64String(payload))) {
                    var subject = json.RootElement.GetProperty("sub");
                    if (subject.ValueKind != JsonValueKind.String) throw new InvalidDataException();
                    string user = subject.GetString();
                    if (string.IsNullOrEmpty(user)) throw new InvalidDataException();
                    foreach (char c in user) if (c < '0' || c > '9') throw new InvalidDataException();
                    mapping.Add(key, new Identity { Token = raw, User = user });
                }
            }
            if (first || mapping.Count == 0) throw new InvalidDataException();
        }
    }
    void Accept(string[] row) {
        if (header == null) {
            header = row; columns = new Dictionary<string, int>(StringComparer.Ordinal);
            for (int i = 0; i < row.Length; i++) columns.Add(row[i], i);
            foreach (string required in new[] { "timeStamp", "elapsed", "label", "responseCode", "success", "URL" })
                if (!columns.ContainsKey(required)) throw new InvalidDataException();
            return;
        }
        if (row.Length != header.Length) throw new InvalidDataException();
        if (row[columns["label"]] != "Execute Seckill") return;
        ordinal++;
        Uri uri;
        if (!Uri.TryCreate(row[columns["URL"]], UriKind.Absolute, out uri) ||
            uri.Scheme != origin.Scheme || uri.Host != origin.Host || uri.Port != origin.Port ||
            uri.UserInfo.Length != 0 || uri.Query.Length != 0 || uri.Fragment.Length != 0)
            throw new InvalidDataException();
        string prefix = "/api/seckill/" + item + "/";
        if (!uri.AbsolutePath.StartsWith(prefix, StringComparison.Ordinal)) throw new InvalidDataException();
        string encoded = uri.AbsolutePath.Substring(prefix.Length);
        if (encoded.Length == 0 || encoded.Contains("/")) throw new InvalidDataException();
        string key = Uri.UnescapeDataString(encoded);
        Identity identity;
        if (!mapping.TryGetValue(key, out identity) || !used.Add(key)) throw new InvalidDataException();
        long start, elapsed;
        bool succeeded;
        if (!long.TryParse(row[columns["timeStamp"]], out start) || start <= 0 ||
            !long.TryParse(row[columns["elapsed"]], out elapsed) || elapsed < 0 ||
            !bool.TryParse(row[columns["success"]], out succeeded)) throw new InvalidDataException();
        if (ordinal % every != 0) return;
        long read = Now();
        var sample = new Sample { Ordinal = ordinal, Start = start, Read = read,
            Due = checked(start + timeout), Next = read, Path = key, User = identity.User, Token = identity.Token };
        sampleCount++;
        int responseCode;
        if (!succeeded || !int.TryParse(row[columns["responseCode"]], out responseCode) || responseCode < 200 || responseCode >= 300) {
            Write(sample, "ENTRY_FAILED", read, "execute_failed"); return;
        }
        pending.Add(sample);
    }
    async Task<Query> Fetch(Sample sample, CancellationToken cancellation) {
        try {
            using (var request = new HttpRequestMessage(HttpMethod.Get, resultUri)) {
                request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", sample.Token);
                using (var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellation)) {
                    if (!response.IsSuccessStatusCode) return new Query { Error = "http_status", At = Now() };
                    // Prevent an erroneous result endpoint from accumulating arbitrary response data.
                    using (var stream = await response.Content.ReadAsStreamAsync(cancellation))
                    using (var buffer = new MemoryStream()) {
                        byte[] chunk = new byte[4096]; int count;
                        while ((count = await stream.ReadAsync(chunk, 0, chunk.Length, cancellation)) > 0) {
                            if (buffer.Length + count > 65536) return new Query { Error = "response_too_large", At = Now() };
                            buffer.Write(chunk, 0, count);
                        }
                        using (var json = JsonDocument.Parse(buffer.ToArray())) {
                            if (json.RootElement.GetProperty("code").GetInt32() != 0)
                                return new Query { Error = "result_code", At = Now() };
                            string status = json.RootElement.GetProperty("data").GetProperty("status").GetString();
                            if (status != "SUCCESS" && status != "FAILED" && status != "WAITING" && status != "NOT_FOUND")
                                return new Query { Error = "result_status", At = Now() };
                            return new Query { Status = status, At = Now() };
                        }
                    }
                }
            }
        } catch (OperationCanceledException) { return new Query { Error = "query_timeout", At = Now() }; }
        catch { return new Query { Error = "query_failed", At = Now() }; }
    }
    async Task Poll() {
        int flights = 0;
        for (int i = pending.Count - 1; i >= 0; i--) {
            Sample sample = pending[i];
            if (sample.Flight != null && sample.Flight.IsCompleted) {
                Query query = await sample.Flight;
                sample.Flight = null; sample.Cancel.Dispose(); sample.Cancel = null;
                if (query.At >= sample.Due) {
                    // A response arriving after this request's observation window is not a visible completion.
                    Write(sample, "UNRESOLVED", Now(), "observation_timeout"); pending.RemoveAt(i); continue;
                }
                if (query.Error != null) {
                    queryErrors++; Write(sample, "UNRESOLVED", query.At, query.Error); pending.RemoveAt(i); continue;
                }
                if (query.Status == "SUCCESS" || query.Status == "FAILED") {
                    Write(sample, query.Status, query.At, ""); pending.RemoveAt(i); continue;
                }
                sample.Next = query.At + interval;
            }
            if (Now() >= sample.Due) {
                if (sample.Flight != null) {
                    sample.Cancel.Cancel(); await sample.Flight;
                    sample.Cancel.Dispose(); sample.Cancel = null;
                }
                Write(sample, "UNRESOLVED", Now(), "observation_timeout"); pending.RemoveAt(i); continue;
            }
            if (sample.Flight != null) flights++;
        }
        // Iterate in intake order; completed samples are removed, releasing capacity.
        foreach (Sample sample in pending) {
            if (flights >= 8) break;
            long now = Now();
            if (sample.Flight != null || sample.Next > now || now >= sample.Due) continue;
            maxPollDelayMs = Math.Max(maxPollDelayMs, now - sample.Next);
            sample.Cancel = new CancellationTokenSource(TimeSpan.FromMilliseconds(Math.Min(5000, sample.Due - now)));
            sample.Flight = Fetch(sample, sample.Cancel.Token); queryCount++; flights++;
        }
    }
    public async Task<int> Run(string baseUrl, string itemId, string tokenFile, string jtlFile,
        string outputFile, string stopFile, int sampleEvery, int pollMilliseconds, double timeoutSeconds) {
        bool intakeFinished = false;
        try {
            if (sampleEvery <= 0 || pollMilliseconds <= 0 || !double.IsFinite(timeoutSeconds) || timeoutSeconds <= 0)
                throw new InvalidDataException();
            if (!Uri.TryCreate(baseUrl, UriKind.Absolute, out origin) ||
                (origin.Scheme != "http" && origin.Scheme != "https") || origin.UserInfo.Length != 0 ||
                origin.AbsolutePath != "/" || origin.Query.Length != 0 || origin.Fragment.Length != 0)
                throw new InvalidDataException();
            if (string.IsNullOrEmpty(itemId)) throw new InvalidDataException();
            foreach (char c in itemId) if (c < '0' || c > '9') throw new InvalidDataException();
            item = itemId; every = sampleEvery; interval = pollMilliseconds;
            timeout = checked((long)(timeoutSeconds * 1000));
            if (timeout < 1) throw new InvalidDataException();
            resultUri = new Uri(origin, "/api/seckill/result/" + item);
            LoadMapping(tokenFile);
            output = new StreamWriter(outputFile, false, new UTF8Encoding(false)); output.AutoFlush = true;
            output.WriteLine("sampleOrdinal,path,userId,requestStartedAtMs,jtlReadAtMs,terminalObservedAtMs,status,visibleLatencyMs,readDelayMs,observationError");
            var handler = new HttpClientHandler { AllowAutoRedirect = false, MaxConnectionsPerServer = 8, UseProxy = false };
            client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
            while (!intakeFinished || pending.Count > 0) {
                if (!intakeFinished) {
                    bool stop = File.Exists(stopFile);
                    if (tail == null && File.Exists(jtlFile)) tail = new SeckillCsvTail(jtlFile);
                    if (tail != null) {
                        foreach (var row in tail.Read(stop)) Accept(row);
                        intakeFinished = tail.Finished;
                        if (intakeFinished && header == null) throw new InvalidDataException();
                    } else if (stop) throw new InvalidDataException();
                }
                await Poll();
                if (!intakeFinished || pending.Count > 0) await Task.Delay(10);
            }
        } catch {
            // Never render underlying exceptions: input/HTTP exceptions can contain tokens or paths.
            inputErrors++;
            foreach (var sample in pending) {
                if (sample.Cancel != null) sample.Cancel.Cancel();
                if (sample.Flight != null) await sample.Flight;
                if (sample.Cancel != null) sample.Cancel.Dispose();
                if (output != null) Write(sample, "UNRESOLVED", Now(), "input_failure");
            }
        } finally {
            if (output != null) output.Dispose();
            if (client != null) client.Dispose();
            if (tail != null) tail.Dispose();
        }
        Console.WriteLine(JsonSerializer.Serialize(new {
            sampleCount, terminalCount, unresolvedCount, entryFailedCount, queryCount, queryErrors,
            inputErrors, maxPollDelayMs, bytesRead = tail == null ? 0 : tail.BytesRead,
            readPasses = tail == null ? 0 : tail.ReadPasses
        }));
        return inputErrors > 0 || queryErrors > 0 ? 2 : 0;
    }
}
'@

$observer = [SeckillResultObserver]::new()
$task = $observer.Run($BaseUrl, $ItemId, $TokenPathFile, $JtlFile, $OutputFile, $StopFile,
    $SampleEvery, $PollIntervalMilliseconds, $ObservationTimeoutSeconds)
exit $task.GetAwaiter().GetResult()
