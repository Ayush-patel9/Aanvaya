# Aanvaya releases

[GitHub Releases](https://github.com/Ayush-patel9/Aanvaya/releases) publishes a tagged source snapshot and two Java 21 packages.

| Package | Use |
| --- | --- |
| `releaselens-api-<version>.jar` | Spring Boot API, Flyway migrations, and same-origin console |
| `releaselens-pipeline-<version>.jar` | Spring Boot worker package. Run individual roles through the [pipeline configuration](PIPELINE.md). |

The public project name is Aanvaya. The package names, Java namespace, and `RELEASELENS_*` variables retain their existing compatibility names.

## Build with the React investigation views

The Docker API build includes the React bundle. The published v0.2.0 API JAR was built with Maven and ships the base console. To build the React views into the JAR from the tagged source, use Java 21, Maven, and Node.js 22.

```sh
mvn -B -ntp clean
npm --prefix backend/console-ui ci
npm --prefix backend/console-ui run build
mvn -B -ntp verify
```

The [Compose setup](PIPELINE.md#run-the-stack) starts the separate Python analysis and LangGraph service alongside the Java packages.

## Publish a version

1. Update the versions in the root, API, and pipeline POMs. Update the corresponding JAR filenames in both Dockerfiles and the README.
2. Run the build and merge the version bump through the protected-branch checks.
3. Create a draft GitHub release with a new `vMAJOR.MINOR.PATCH` tag targeting the full SHA of the tested `main` commit. Describe changes and deployment requirements in the notes.
4. Dispatch `gh workflow run release.yml --ref main -f tag=vMAJOR.MINOR.PATCH`. The workflow builds the Java modules, uploads the two versioned JARs, and publishes the release.
5. Verify the published tag target and both downloadable assets. Existing published tags identify their original source snapshots.
