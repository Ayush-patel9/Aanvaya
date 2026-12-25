package dev.releaselens.pipeline;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "changes")
class ChangesWorker {
    private final EvidenceJobs jobs;
    private final EvidenceHttp http;
    private final String github;
    private final String token;

    ChangesWorker(EvidenceJobs jobs, EvidenceHttp http,
            @Value("${releaselens.pipeline.github-api-url}") String github,
            @Value("${releaselens.pipeline.github-token}") String token) {
        this.jobs = jobs;
        this.http = http;
        this.github = github.replaceFirst("/+$", "");
        this.token = token;
    }

    record ChangedFile(String path, String status, int additions, int deletions) {}

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() {
        jobs.process("changes", this::collect);
    }

    private Map<String, Object> collect(EvidenceJobs.Job job) {
        if (job.baselineCommitSha() == null) {
            return Map.of("status", "NO_BASELINE");
        }
        String range = job.baselineCommitSha() + "..." + job.commitSha();
        String link = "https://github.com/" + job.repository() + "/compare/" + range;
        if (job.baselineCommitSha().equals(job.commitSha())) {
            return Map.of("status", "COLLECTED", "relation", "identical", "totalCommits", 0,
                    "files", List.of(), "compareUrl", link);
        }
        var comparison = http.get(URI.create(github + "/repos/" + job.repository() + "/compare/" + range
                + "?per_page=1"), token);
        var files = comparison.path("files");
        if (!files.isArray() || !comparison.path("total_commits").isIntegralNumber()) {
            throw new EvidenceHttp.Unavailable("GitHub returned an invalid commit comparison");
        }
        var changes = new ArrayList<ChangedFile>();
        for (var file : files) {
            if (changes.size() == 50) {
                break;
            }
            changes.add(new ChangedFile(file.path("filename").asString(), file.path("status").asString(),
                    file.path("additions").asInt(), file.path("deletions").asInt()));
        }
        return Map.of("status", "COLLECTED", "relation", comparison.path("status").asString(),
                "totalCommits", comparison.path("total_commits").asInt(), "files", changes,
                "filesTruncated", files.size() > changes.size(), "compareUrl", link);
    }
}
