# Thin wrapper over Gradle, in the style of the other ~/code/android apps.
# make            build the debug APK (arm64 only)
# make run        build, install and launch on the adb device
# make test       host test of the native core (cc, no Android needed)
APP_ID  = dev.sloopnative
ABIS   ?= arm64-v8a
# the NDK installed here is 25; the project pins 27.2 by default (override: make NDK_VER=...)
NDK_VER ?= 25.2.9519653
ADB    ?= ../platform-tools/adb
CC     ?= cc
DEVICE ?= $(or $(ANDROID_DEVICE),$(shell $(ADB) devices | awk 'NR>1 && $$2=="device" {print $$1; exit}'))
APK     = app/build/outputs/apk/debug/app-debug.apk
GRADLE  = ./gradlew -PfmAbis=$(ABIS) -PndkVer=$(NDK_VER)
CPP     = app/src/main/cpp

all: $(APK)

$(APK): FORCE
	$(GRADLE) assembleDebug

install: $(APK)
	$(ADB) $(if $(DEVICE),-s $(DEVICE)) install -r $(APK)

run: install
	$(ADB) $(if $(DEVICE),-s $(DEVICE)) shell am start -n $(APP_ID)/.MainActivity

host/smoke: host/smoke.c $(wildcard $(CPP)/port/*) FORCE
	$(CC) -O2 -std=gnu11 -w -fno-strict-aliasing -fwrapv -I$(CPP)/sloop/gen -I$(CPP)/sloop/firmware/src -I$(CPP)/port \
		$(CPP)/port/sloop_core.c host/smoke.c -lm -o $@

test: host/smoke
	mkdir -p out && rm -f out/*.bin && host/smoke out && host/smoke out reload

web/sloop.wasm: $(wildcard $(CPP)/port/*) FORCE
	web/build.sh

web: web/sloop.wasm

web-serve: web
	cd web && python3 -m http.server 8077

clean:
	$(GRADLE) clean
	rm -rf host/smoke out

FORCE:
.PHONY: web web-serve all install run test clean FORCE
