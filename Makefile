SHELL := /bin/bash
CASE ?= F1
STACK ?=
export STACK

.PHONY: prepare demo-up demo-down demo-case demo-normal demo-repeat demo-reset demo-seed evaluate demo-status demo-logs kb-bench test web-build restart-platform
prepare:
	@bash deploy/run.sh prepare
demo-up:
	@bash deploy/run.sh up
demo-down:
	@bash deploy/run.sh down
demo-status:
	@bash deploy/run.sh ps
demo-logs:
	@bash deploy/run.sh logs
demo-case:
	@.venv/bin/python evaluation/demo.py "$(CASE)"
demo-normal:
	@.venv/bin/python evaluation/demo.py NORMAL
demo-repeat:
	@.venv/bin/python evaluation/demo.py K1
demo-reset:
	@.venv/bin/python evaluation/demo.py reset
demo-seed:
	@.venv/bin/python evaluation/demo.py seed
evaluate:
	@.venv/bin/python evaluation/demo.py evaluate
kb-bench:
	@bash deploy/run.sh bench
test:
	@WEB_DIR=web/dist .venv/bin/python -m unittest discover -s evaluation -p 'test_*.py' -v
web-build:
	@npm --prefix web run build
restart-platform:
	@bash deploy/run.sh restart
