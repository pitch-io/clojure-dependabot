# Dependabot for Clojure projects

Dependabot doesn't directly support Clojure projects, but it is possible to send the dependencies list to Dependabot through GitHub [Submission API](https://docs.github.com/en/code-security/supply-chain-security/understanding-your-software-supply-chain/using-the-dependency-submission-api).

This GitHub Action looks for all `project.clj`, `deps.edn` and `bb.edn` in the repository and sends the list of dependencies (both primary dependencies and transitive dependencies) to Dependabot. If enabled, it can open pull-requests to update packages.

For a `bb.edn`, its `:deps` and its tasks' `:extra-deps` are reported, the latter with the `development` scope if only tasks use them. The libraries built into babashka are not. A `bb.edn` without any dependencies is left out of the summary. A `bb.edn` that isn't plain EDN (e.g. a task uses `#(...)`) is still reported to Dependabot, but [antq](https://github.com/liquidz/antq) can't read it, so its outdated dependencies aren't listed and pull-requests can't update it.

**Maintainers:** ☁️ Pitch Cloud Engineering Team (https://www.pitch.com)

## Required Tokens

The Action requires the following environment variables to submit dependency snapshots to the [dependency submission API](https://docs.github.com/en/rest/dependency-graph/dependency-submission), and for the GitHub CLI to list GitHub Security Alerts (GHSA) and to create auto-pull-requests for dependencies updates. Both a Personal Access Token (PAT) and GitHub Token (`github.token`) are required: the Action needs a PAT because GitHub Token cannot be used to list security alerts for security reasons ([_"Granting access to security alerts"_](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/enabling-features-for-your-repository/managing-security-and-analysis-settings-for-your-repository#granting-access-to-security-alerts)), and the Action cannot open pull-requests as `github-actions (bot)` if it doesn't use the GitHub Token.

- GitHub Personal Access Token to run GitHub CLI (recommended privileges: `repo:all`)
- `github.token`
- `github.repository`
- `github.ref`
- `github.sha`
- `github.workspace`

## Example

```yaml
---
name: Dependabot for Clojure

on:
  workflow_dispatch:

env:
  GITHUB_PAT: ${{ secrets.PAT }}
  GITHUB_TOKEN: ${{ github.token }}
  GITHUB_REPOSITORY: ${{ github.repository }}
  GITHUB_REF: ${{ github.ref }}
  GITHUB_SHA: ${{ github.sha }}
  GITHUB_WORKSPACE: ${{ github.workspace }}

jobs:
  dependabot:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v7
      - name: Dependabot for Clojure
        uses: pitch-io/clojure-dependabot@main
        with:
          labels: "third-party,bug"
          reviewers: "luigigubello"
          directory: "foo/bar"
```

See [`action.yml`](./action.yml) for more details on each option.

## Development

This project is configured to use [`asdf`](https://asdf-vm.com/) to manage its environment.

```sh
asdf plugin add clojure https://github.com/asdf-community/asdf-clojure.git
asdf plugin add babashka https://github.com/pitch-io/asdf-babashka.git
asdf plugin add lein https://github.com/miorimmax/asdf-lein.git
asdf install
```

You can run the code in the production Docker container with `./scripts/docker.sh` or locally with `./scripts/local.sh`.
You will need to set environment variables for these scripts to run.
You can look at the source code, or run them and they will raise errors and tell you what variables to set.

**NOTE:** Running the these scripts will communicate with the GitHub API and will manage tickets and PRs.
If this is not desirable, you will need to set up a dummy repo to test against.

Test your changes by running:

```sh
bb test:bb
```

## Security

If you find a security vulnerability, please report it privately at [security@pitch.com](mailto:security@pitch.com).
