//usr/bin/env jbang "$0" "$@" ; exit $?

//DEPS org.kohsuke:github-api:1.326
//DEPS info.picocli:picocli:4.7.6
//DEPS com.fasterxml.jackson:jackson-bom:2.19.2@pom
//DEPS com.fasterxml.jackson.core:jackson-databind
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310
//DEPS com.fasterxml.jackson.dataformat:jackson-dataformat-yaml

import org.kohsuke.github.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Command(name = "report", mixinStandardHelpOptions = true,
		description = "Takes care of updating an issue depending on the status of the build")
class Report implements Runnable {

	private static final String STATUS_MARKER = "<!-- status.quarkus.io/status:";
	private static final String END_OF_MARKER = "-->";
	private static final Pattern STATUS_PATTERN = Pattern.compile(STATUS_MARKER + "(.*?)" + END_OF_MARKER, Pattern.DOTALL);

	private static final String QUARKUS_REPOSITORY = "quarkusio/quarkus";
	private static final int MAX_LISTED_PULL_REQUESTS = 20;
	private static final int MAX_WALKED_COMMITS = 200;
	// each level adds 2 to the query depth and GitHub caps it at 25
	private static final int FIRST_PARENT_CHAIN_DEPTH = 10;
	private static final String FIRST_PARENT_CHAIN_QUERY = """
			query($owner: String!, $name: String!, $head: GitObjectID!) {
			  repository(owner: $owner, name: $name) {
			    object(oid: $head) {
			      ...commitFields
			      %s
			    }
			  }
			}
			fragment commitFields on Commit {
			  oid
			  associatedPullRequests(first: 5) { nodes { number title url merged } }
			}
			""".formatted("... on Commit { parents(first: 1) { nodes { ...commitFields ".repeat(FIRST_PARENT_CHAIN_DEPTH)
					+ "} } }".repeat(FIRST_PARENT_CHAIN_DEPTH));
	private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper(new YAMLFactory());

	static {
		OBJECT_MAPPER.registerModule(new JavaTimeModule());
		OBJECT_MAPPER.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
	}

	@Option(names = "token", description = "Github token to use when calling the Github API")
	private String token;

	@Option(names = "status", description = "The status of the CI run")
	private String status;

	@Option(names = "issueRepo", description = "The repository where the issue resides (i.e. quarkusio/quarkus)")
	private String issueRepo;

	@Option(names = "issueNumber", description = "The issue to update")
	private Integer issueNumber;

	@Option(names = "thisRepo", description = "The repository for which we are reporting the CI status")
	private String thisRepo;

	@Option(names = "runId", description = "The ID of the Github Action run for which we are reporting the CI status")
	private Long runId;

	@Option(names = "quarkusSha", description = "The Git sha of the Quarkus build")
	private String quarkusSha;

	@Option(names = "projectSha", description = "The Git sha of the current project under test")
	private String projectSha;

	@Option(names = "builtFromSource", description = "Whether Quarkus was built from source instead of using a pre-built snapshot")
	private boolean builtFromSource;

	@Option(names = "quarkusBranch", description = "The Quarkus branch used for the build")
	private String quarkusBranch;

	@Option(names = "quarkusVersion", description = "The Quarkus version used for the build")
	private String quarkusVersion;

	@Override
	public void run() {
		try {
			final boolean succeed = "success".equalsIgnoreCase(status);
			if ("cancelled".equalsIgnoreCase(status)) {
				System.out.println("Job status is `cancelled` - exiting");
				System.exit(0);
			}

			System.out.println(String.format("The CI build had status %s.", status));

			final String buildNote = builtFromSource
					? String.format("\n* **Note:** Quarkus was built from source (branch: `%s`, version: `%s`)", quarkusBranch, quarkusVersion)
					: "";

			final GitHub github = new GitHubBuilder().withOAuthToken(token).build();
			final GHRepository repository = github.getRepository(issueRepo);

			final GHIssue issue = repository.getIssue(issueNumber);
			if (issue == null) {
				System.out.println(String.format("Unable to find the issue %s in project %s", issueNumber, issueRepo));
				System.exit(-1);
			} else {
				System.out.println(String.format("Report issue found: %s - %s", issue.getTitle(), issue.getHtmlUrl().toString()));
				System.out.println(String.format("The issue is currently %s", issue.getState().toString()));
			}

			Status existingStatus = extractStatus(issue.getBody());
			State newState = new State(Instant.now(), quarkusSha, projectSha);

			final State firstFailure;
			final State lastFailure;
			final State lastSuccess;

			if (succeed) {
				firstFailure = null;
				lastFailure = null;
				lastSuccess = newState;

				if (isOpen(issue)) {
					// close issue with a comment
					final GHIssueComment comment = issue.comment(String.format("Build fixed:\n* Link to latest CI run: https://github.com/%s/actions/runs/%s%s", thisRepo, runId, buildNote));
					issue.close();
					System.out.println(String.format("Comment added on issue %s - %s, the issue has also been closed", issue.getHtmlUrl().toString(), comment.getHtmlUrl().toString()));
				} else {
					System.out.println("Nothing to do - the build passed and the issue is already closed");
				}
			} else {
				lastSuccess = State.KEEP_EXISTING;
				lastFailure = newState;

				if (isOpen(issue)) {
					final GHIssueComment comment = issue.comment(String.format("The build is still failing:\n* Link to latest CI run: https://github.com/%s/actions/runs/%s%s", thisRepo, runId, buildNote));
					System.out.println(String.format("Comment added on issue %s - %s", issue.getHtmlUrl().toString(), comment.getHtmlUrl().toString()));

					// for old reports, we won't have the first failure previously set so let's set it to the new state as an approximation
					firstFailure = existingStatus.firstFailure() != null ? State.KEEP_EXISTING : newState;
				} else {
					issue.reopen();
					final String suspects = describeSuspectPullRequests(github, existingStatus);
					final GHIssueComment comment = issue.comment(String.format("Unfortunately, the build failed:\n* Link to latest CI run: https://github.com/%s/actions/runs/%s%s%s", thisRepo, runId, buildNote, suspects));
					System.out.println(String.format("Comment added on issue %s - %s, the issue has been re-opened", issue.getHtmlUrl().toString(), comment.getHtmlUrl().toString()));

					firstFailure = newState;
				}
			}

			Status newStatus;
			if (existingStatus != null) {
				newStatus = new Status(Instant.now(), !succeed, thisRepo, runId, quarkusSha, projectSha,
						firstFailure == State.KEEP_EXISTING ? existingStatus.firstFailure() : firstFailure,
						lastFailure == State.KEEP_EXISTING ? existingStatus.lastFailure() : lastFailure,
						lastSuccess == State.KEEP_EXISTING ? existingStatus.lastSuccess() : lastSuccess);
			} else {
				newStatus = new Status(Instant.now(), !succeed, thisRepo, runId, quarkusSha, projectSha,
						firstFailure, lastFailure, lastSuccess);
			}

			issue.setBody(appendStatusInformation(issue.getBody(), newStatus));
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * Lists the pull requests merged since the last successful build: one of them most likely turned the build red.
	 * This is best effort: any problem results in an empty description.
	 */
	private String describeSuspectPullRequests(GitHub github, Status existingStatus) {
		if (existingStatus == null || existingStatus.lastSuccess() == null) {
			return "";
		}

		State lastSuccess = existingStatus.lastSuccess();
		StringBuilder description = new StringBuilder();
		appendSuspectPullRequests(description, github, "Quarkus", QUARKUS_REPOSITORY, lastSuccess.quarkusSha(), quarkusSha);
		appendSuspectPullRequests(description, github, "Project", thisRepo, lastSuccess.projectSha(), projectSha);

		return description.isEmpty() ? "" : "\n* Pull requests merged since the last successful build:" + description;
	}

	private void appendSuspectPullRequests(StringBuilder description, GitHub github, String label, String repositoryName,
			String baseSha, String headSha) {
		// without the current commit, the build broke before testing this repository
		if (repositoryName == null || isBlank(headSha) || headSha.equals(baseSha)) {
			return;
		}
		if (isBlank(baseSha)) {
			description.append(String.format("\n  * %s: the commit of the last success is unknown", label));
			return;
		}

		Optional<List<PullRequest>> pullRequests;
		try {
			pullRequests = findMergedPullRequests(github.getRepository(repositoryName), baseSha, headSha);
		} catch (Exception e) {
			System.out.println(String.format("Warning: unable to find the pull requests merged in %s between %s and %s: %s",
					repositoryName, baseSha, headSha, e.getMessage()));
			return;
		}

		description.append(String.format("\n  * %s ([full diff](https://github.com/%s/compare/%s...%s)):", label,
				repositoryName, baseSha, headSha));
		if (pullRequests.isEmpty()) {
			description.append(" the pull requests could not be listed");
		} else if (pullRequests.get().isEmpty()) {
			description.append(" no pull requests found");
		} else {
			for (PullRequest pullRequest : pullRequests.get().stream().limit(MAX_LISTED_PULL_REQUESTS).toList()) {
				description.append(String.format("\n    * [%s#%d](%s) - %s", repositoryName, pullRequest.number(),
						pullRequest.url(), escapeMarkdown(pullRequest.title())));
			}
			if (pullRequests.get().size() > MAX_LISTED_PULL_REQUESTS) {
				description.append(String.format("\n    * ... and %d more", pullRequests.get().size() - MAX_LISTED_PULL_REQUESTS));
			}
		}
	}

	/**
	 * Walks back the first-parent chain from head to base, so that we only visit the commits that landed on the branch
	 * (merge commits, squashed or rebased commits) and not the individual commits of each pull request.
	 *
	 * @return the merged pull requests, most recent first, or empty if they can't be listed: base is not an ancestor
	 *         of head (e.g. the last success was on another branch) or too many commits landed in between
	 */
	private Optional<List<PullRequest>> findMergedPullRequests(GHRepository repository, String baseSha, String headSha)
			throws IOException, InterruptedException {
		if (repository.getCompare(baseSha, headSha).getStatus() != GHCompare.Status.ahead) {
			return Optional.empty();
		}

		Map<Integer, PullRequest> pullRequests = new LinkedHashMap<>();
		String currentSha = headSha;
		int walked = 0;
		while (true) {
			JsonNode commit = queryFirstParentChain(repository, currentSha);
			// the deepest commit of the chain has no parents field: the next query starts from it
			while (commit.has("parents")) {
				if (commit.get("oid").asText().equals(baseSha)) {
					return Optional.of(List.copyOf(pullRequests.values()));
				}
				if (walked++ == MAX_WALKED_COMMITS) {
					return Optional.empty();
				}
				for (JsonNode pullRequest : commit.get("associatedPullRequests").get("nodes")) {
					if (pullRequest.get("merged").asBoolean()) {
						pullRequests.putIfAbsent(pullRequest.get("number").asInt(), new PullRequest(
								pullRequest.get("number").asInt(), pullRequest.get("title").asText(), pullRequest.get("url").asText()));
					}
				}
				JsonNode parents = commit.get("parents").get("nodes");
				if (parents.isEmpty()) {
					return Optional.empty();
				}
				commit = parents.get(0);
			}
			currentSha = commit.get("oid").asText();
		}
	}

	/**
	 * Returns the given commit and its first parents, nested, as deep as the GitHub GraphQL API allows.
	 */
	private JsonNode queryFirstParentChain(GHRepository repository, String headSha) throws IOException, InterruptedException {
		ObjectNode request = JSON_MAPPER.createObjectNode();
		request.put("query", FIRST_PARENT_CHAIN_QUERY);
		request.putObject("variables")
				.put("owner", repository.getOwnerName())
				.put("name", repository.getName())
				.put("head", headSha);

		HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("https://api.github.com/graphql"))
				.header("Authorization", "Bearer " + token)
				.POST(HttpRequest.BodyPublishers.ofString(JSON_MAPPER.writeValueAsString(request)))
				.build(), HttpResponse.BodyHandlers.ofString());
		JsonNode json = JSON_MAPPER.readTree(response.body());
		JsonNode commit = json.at("/data/repository/object");
		if (response.statusCode() != 200 || json.has("errors") || commit.isMissingNode() || commit.isNull()) {
			throw new IOException("Unable to query the first-parent chain of " + headSha + ": " + response.body());
		}
		return commit;
	}

	private static String escapeMarkdown(String text) {
		return text == null ? "" : text.replace("[", "\\[").replace("]", "\\]").replace("<", "&lt;").replace("@", "@\u200B");
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

	private static boolean isOpen(GHIssue issue) {
		return (issue.getState() == GHIssueState.OPEN);
	}

	public static void main(String... args) {
		int exitCode = new CommandLine(new Report()).execute(args);
		System.exit(exitCode);
	}

	public String appendStatusInformation(String body, Status status) {
		try {
			String descriptor = STATUS_MARKER + "\n" + OBJECT_MAPPER.writeValueAsString(status) + END_OF_MARKER;

			if (!body.contains(STATUS_MARKER)) {
				return body + "\n\n" + descriptor;
			}

			return STATUS_PATTERN.matcher(body).replaceFirst(descriptor);
		} catch (Exception e) {
			throw new IllegalStateException("Unable to update the status descriptor", e);
		}
	}

	public Status extractStatus(String body) {
		if (body == null || body.isBlank()) {
			return null;
		}

		Matcher matcher = STATUS_PATTERN.matcher(body);
		if (!matcher.find()) {
			return null;
		}

		try {
			return OBJECT_MAPPER.readValue(matcher.group(1), Status.class);
		} catch (Exception e) {
			System.out.println("Warning: unable to extract Status from issue body: " + e.getMessage());
			return null;
		}
	}

	public record Status(Instant updatedAt, boolean failure, String repository, Long runId,
		String quarkusSha, String projectSha, State firstFailure, State lastFailure, State lastSuccess) {
    }

	public record PullRequest(int number, String title, String url) {
	}

	public record State(Instant date, String quarkusSha, String projectSha) {

		/**
		 * Sentinel value to keep the existing value.
		 */
		private static final State KEEP_EXISTING = new State(null, null, null);
	}
}
