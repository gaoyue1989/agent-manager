PYTHON ?= python3
IMAGE ?= oaf-data-gateway:latest

.PHONY: test run docker-build

test:
	$(PYTHON) -m pytest -q

run:
	GATEWAY_CONFIG=config/datasources.example.yaml $(PYTHON) -m data_gateway

docker-build:
	docker build -t $(IMAGE) .
