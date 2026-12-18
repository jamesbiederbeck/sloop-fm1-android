# Thin wrapper over Gradle + cargo, in the style of the other ~/code/android apps.
# make            build the debug APK (arm64 only)
# make run        build, install and launch on the adb device
# make test       host tests (cargo, no Android needed)
APP_ID  = dev.fm1port
ABIS   ?= arm64-v8a
# the NDK installed here is 25; the project pins 27.2 by default (override: make NDK_VER=...)
NDK_VER ?= 25.2.9519653
ADB    ?= ../platform-tools/adb
DEVICE ?= $(or $(ANDROID_DEVICE),$(shell $(ADB) devices | awk 'NR>1 && $$2=="device" {print $$1; exit}'))
APK     = app/build/outputs/apk/debug/app-debug.apk
GRADLE  = ./gradlew -PfmAbis=$(ABIS) -PndkVer=$(NDK_VER)

all: $(APK)

$(APK): FORCE
	$(GRADLE) assembleDebug

install: $(APK)
	$(ADB) $(if $(DEVICE),-s $(DEVICE)) install -r $(APK)

run: install
	$(ADB) $(if $(DEVICE),-s $(DEVICE)) shell am start -n $(APP_ID)/.MainActivity

test:
	cd native && cargo test --release

clean:
	$(GRADLE) clean
	cd native && cargo clean

FORCE:
.PHONY: all install run test clean FORCE
