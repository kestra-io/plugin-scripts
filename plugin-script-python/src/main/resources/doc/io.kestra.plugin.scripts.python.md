# How to use the Python plugin

Run Python code inline or from files, with full control over dependencies, the container image, and the execution environment.

## Common properties

`containerImage` sets the Python image used for execution — defaults to a Kestra-managed Python image. Use a custom image (e.g., `python:3.12-slim`) or one pre-built with your dependencies to avoid installing them at runtime.

`taskRunner` controls where the script runs. The default is Docker (isolated container on the local worker). Set it to `Process` to run directly on the worker without a container, or to a [Kubernetes task runner](https://kestra.io/docs/workflow-components/task-runners) to run in a remote cluster.

`dependencies` and `requirementsFile` are installed where the script runs. With the `Process` task runner they are installed on the worker. With any other task runner they are installed inside the task runner, in a separate run before the script (one extra container or pod start on a cache miss). The image must provide `pip` or `uv`, and package index, proxy or TLS settings must come from the task `env` or the image.

When using the `UV` package manager (the default) with the `Process` task runner, Kestra downloads and installs `uv` automatically if it is missing from the worker, verifying the installer's SHA-256 checksum against a pinned, known-good value before executing it. On locked-down or air-gapped workers, disable this download with `uvAutoInstallEnabled: false` and pre-install `uv` on the worker instead (or expose it via the `UV_PATH` environment variable). Use `uvInstallerVersion` / `uvInstallerSha256` to bump the auto-installed `uv` version without waiting for a plugin release. The worker's proxy and TLS environment variables now reach uv, so uv commands behind a proxy or with a private CA work without extra plugin configuration. When uv is missing, the plugin downloads its installer itself, and that download uses the JVM proxy settings and the JVM truststore instead of these variables.

## Tasks

`Script` runs inline Python code defined in the `script` property — best for short, flow-specific logic. `Commands` runs shell commands (e.g., `python main.py`) against script files; use it when your code lives in [namespace files](https://kestra.io/docs/concepts/namespace-files) shared across flows, or is cloned from a Git repository with a preceding `Clone` task.

Install dependencies with `beforeCommands` (e.g., `["pip install pandas requests"]`) or bake them into a custom `containerImage`. For larger dependency sets, store a `requirements.txt` as a namespace file (or in internal storage) and point the `requirementsFile` property at it, using a relative path, a `nsfile://` URI or a `kestra://` URI. Its content is merged with `dependencies` and cached like them, which `pip install -r requirements.txt` in `beforeCommands` does not do. The same `Commands`/`Script` pattern applies to all other language submodules in this plugin (Shell, Node, R, Go, and others).

## DataFrame libraries

Both tasks run any pip-installable library, so a DataFrame engine needs no dedicated plugin. List it under the `dependencies` property and Kestra installs it in the task image before the script runs:

- **pandas**: the most common DataFrame library, and a good default when your team already knows it.
- **Polars**: a faster, more memory-efficient alternative with a similar API, useful for large CSV, Ion, or Parquet transforms.

The flow below installs Polars with `dependencies`, aggregates a CSV file per customer, and stores the result as a Parquet file in Kestra's internal storage:

```yaml
id: aggregate_customer_orders
namespace: company.team

tasks:
  - id: download
    type: io.kestra.plugin.core.http.Download
    uri: https://huggingface.co/datasets/kestra/datasets/raw/main/csv/orders.csv

  - id: total_per_customer
    type: io.kestra.plugin.scripts.python.Script
    containerImage: python:3.12-slim
    dependencies:
      - polars
    inputFiles:
      orders.csv: "{{ outputs.download.uri }}"
    outputFiles:
      - "orders_by_customer.parquet"
    script: |
      import polars as pl

      orders_by_customer = (
          pl.scan_csv("orders.csv")
          .group_by("customer_email")
          .agg(
              pl.col("total").sum().alias("total_spent"),
              pl.len().alias("orders_count")
          )
          .sort("total_spent", descending=True)
          .collect()
      )
      orders_by_customer.write_parquet("orders_by_customer.parquet")
```

`scan_csv` builds a lazy plan, so large files are not fully loaded in memory. `outputFiles` then stores the result so downstream tasks can pick it up with `{{ outputs.total_per_customer.outputFiles['orders_by_customer.parquet'] }}`.
