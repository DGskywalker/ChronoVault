# ChronoVault build and reproduction pipeline.
#   make all PROFILE=small    build, test, generate SYNTHETIC data, run every experiment,
#                             render figures + README + dashboard data from the results
#   make showcase             build the dashboard, screenshot it, assemble output/, re-render README
#                             (LOGS="a.log b.log" copies run logs into output/logs)
PROFILE ?= small
PY      := .venv/bin/python
SHELL   := /bin/bash
ENV     := source scripts/env.sh &&

.PHONY: all build native engine test test-java test-py coverage data quality demo bench bench-e2e bench-jmh \
        figures readme dashboard-data dashboard showcase corpus clean minio

all: build test data quality demo bench figures dashboard-data readme

build: native engine

native:
	cmake -S native -B native/build -DCMAKE_BUILD_TYPE=Release >/dev/null
	cmake --build native/build -j 8
	native/build/native_selftest

engine:
	$(ENV) mvn -q -pl engine -am package -DskipTests

test: test-java test-py

test-java:
	$(ENV) mvn -q -pl engine verify

test-py:
	$(PY) -m pytest -q clients/python/tests datasets/tests --cov=clients/python/chronovault --cov-report=term --cov-report=json:benchmarks/results/coverage_python.json --cov-fail-under=85

coverage: test-java test-py
	@echo "Java report: engine/target/site/jacoco/index.html"

corpus:
	$(PY) tests/differential/gen_corpus.py

data:
	$(PY) datasets/synthetic.py --profile $(PROFILE) --out data/synthetic/$(PROFILE)

quality: data
	$(PY) datasets/quality_eval.py --data data/synthetic/$(PROFILE)

demo: data
	$(PY) demos/reproducible_backtest.py --data data/synthetic/$(PROFILE)

bench: bench-e2e bench-jmh

bench-e2e:
	$(PY) benchmarks/e2e.py --profile $(PROFILE)

bench-jmh:
	scripts/run_jmh.sh

figures:
	$(PY) scripts/figures.py

dashboard-data:
	$(PY) scripts/export_dashboard.py

readme:
	$(PY) scripts/render_readme.py

dashboard: dashboard-data
	cd dashboard && npm ci && npm run build

# output/: SQL session, dashboard screenshots (needs a local Chrome/Chromium/Brave/Edge), figures, results
showcase: dashboard figures
	$(PY) scripts/capture_dashboard.py
	$(PY) scripts/collect_output.py $(foreach f,$(wildcard $(LOGS)),--log $(f))
	$(PY) scripts/render_readme.py

minio:
	scripts/minio_local.sh

clean:
	rm -rf native/build engine/target benchmarks/jmh/target dashboard/out dashboard/.next
