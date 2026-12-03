const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated users are denied across all collections", async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauth.collection("users").doc(ALICE_UID).get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).collection("threads").get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).collection("blueprints").get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).collection("rules").get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).collection("widgets").get());
});

test("UserProfile: owner create, partial update, immutable fields, and cross-user denial", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      operatorName: "Josh",
      voiceEnabled: true,
      jarvisAutoBoot: true,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      operatorName: "Joshua",
      voiceEnabled: false,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
});

test("AgentSlot: owner CRUD, slot bounds, and @DocumentId exclusion", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("agents").doc("slot_1").set({
      userId: ALICE_UID,
      slotIndex: 1,
      nickname: "hermes-p920",
      tailscaleIp: "100.64.0.10",
      deviceLabel: "Lenovo ThinkStation P920",
      modelName: "upstage/solar-mini4:free",
      colorIndex: 0,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("agents").doc("slot_8").set({
      userId: ALICE_UID,
      slotIndex: 8,
      nickname: "overflow",
      tailscaleIp: "100.64.0.18",
      deviceLabel: "Extra",
      modelName: "upstage/solar-mini4:free",
      colorIndex: 0,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("agents").get());
});

test("MeshThread and MeshMessage: isolated thread creation, parent existence gate, and cross-user denial", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("threads").doc("dm_p920_laptop1").set({
      userId: ALICE_UID,
      title: "DM: p920 <-> laptop1",
      mode: "AGENT_DM",
      participants: ["hermes-p920", "laptop-1"],
      autoRelayTurns: 4,
      paused: false,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    aliceDb
      .collection("users").doc(ALICE_UID)
      .collection("threads").doc("dm_p920_laptop1")
      .collection("messages").doc("msg_1")
      .set({
        userId: ALICE_UID,
        threadId: "dm_p920_laptop1",
        sender: "Josh",
        target: "hermes-p920",
        body: "Coordinate GPU tasks with laptop-1.",
        messageType: "CHAT",
        fromMe: true,
        timestampMs: Date.now() - 2000,
        createdAt: new Date(Date.now() - 1000),
      })
  );

  await assertFails(
    aliceDb
      .collection("users").doc(ALICE_UID)
      .collection("threads").doc("nonexistent_thread")
      .collection("messages").doc("msg_orphan")
      .set({
        userId: ALICE_UID,
        threadId: "nonexistent_thread",
        sender: "Josh",
        target: "@all",
        body: "Orphan",
        messageType: "CHAT",
        fromMe: true,
        timestampMs: Date.now() - 2000,
        createdAt: new Date(Date.now() - 1000),
      })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("threads").get());
});

test("AppBlueprint, DynamicRule, and DynamicWidget: live reshaping schema enforcement & isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("blueprints").doc("active").set({
      userId: ALICE_UID,
      themeName: "Crimson Iron",
      primaryHex: "#FF4D6D",
      backgroundHex: "#0D0A0E",
      surfaceHex: "#19131C",
      accentHex: "#FFB703",
      layoutDensity: "COMPACT",
      cornerRadiusDp: 10,
      fontScale: 1.0,
      tabOrder: ["MESH", "NODES", "FORGE"],
      showTelemetryBar: true,
      showJarvisOrb: true,
      jarvisPersona: "You are Jarvis, Josh's calm British-inspired AI orchestrator.",
      jarvisVoiceRate: 1.04,
      jarvisVoicePitch: 0.9,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("blueprints").doc("active").update({
      primaryHex: "#7AA2F7",
      layoutDensity: "BALANCED",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject invalid hex color
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("blueprints").doc("active").update({
      primaryHex: "not-a-hex",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Rule creation & validation
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("rules").doc("rule_1").set({
      userId: ALICE_UID,
      name: "Forward Laptop-1 alerts to P920",
      triggerType: "ON_KEYWORD",
      triggerFilter: "gpu",
      actionType: "FORWARD_TO_AGENT",
      actionTarget: "hermes-p920",
      actionPayload: "Inspect GPU workload",
      enabled: true,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Enabled rules must use only implemented trigger/action combinations.
  const ruleCollection = aliceDb.collection("users").doc(ALICE_UID).collection("rules");
  const ruleBase = {
    userId: ALICE_UID,
    name: "Legacy compatibility test",
    triggerType: "ON_KEYWORD",
    triggerFilter: "gpu",
    actionType: "FORWARD_TO_AGENT",
    actionTarget: "hermes-p920",
    actionPayload: "Inspect GPU workload",
    enabled: true,
    createdAt: ts,
    updatedAt: ts,
  };

  await assertFails(ruleCollection.doc("unsupported_trigger").set({
    ...ruleBase,
    triggerType: "ON_AGENT_ONLINE",
  }));
  await assertFails(ruleCollection.doc("unsupported_action").set({
    ...ruleBase,
    actionType: "START_AGENT_DM",
  }));
  await assertFails(ruleCollection.doc("empty_keyword").set({
    ...ruleBase,
    triggerFilter: "",
  }));

  // Keep legacy definitions readable and disable-able, but never re-enable them
  // until the corresponding trigger and action are implemented.
  await assertSucceeds(ruleCollection.doc("legacy_disabled").set({
    ...ruleBase,
    triggerType: "ON_AGENT_ONLINE",
    actionType: "START_AGENT_DM",
    enabled: false,
  }));
  await assertFails(ruleCollection.doc("legacy_disabled").update({
    enabled: true,
    updatedAt: new Date(Date.now() - 500),
  }));
  await assertSucceeds(ruleCollection.doc("legacy_disabled").update({
    enabled: false,
    updatedAt: new Date(Date.now() - 400),
  }));
  await assertSucceeds(ruleCollection.doc("future_disabled").set({
    ...ruleBase,
    triggerType: "ON_FUTURE_EVENT",
    actionType: "FUTURE_ACTION",
    enabled: false,
  }));
  await assertFails(ruleCollection.doc("future_disabled").update({
    enabled: true,
    updatedAt: new Date(Date.now() - 300),
  }));
  await assertSucceeds(ruleCollection.doc("future_disabled").update({
    enabled: false,
    updatedAt: new Date(Date.now() - 200),
  }));

  // Widget creation & validation
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("widgets").doc("widget_1").set({
      userId: ALICE_UID,
      title: "P920 GPU Check",
      widgetType: "QUICK_PROMPT",
      targetAgent: "hermes-p920",
      commandText: "Report nvidia-smi and CPU load",
      accentHex: "#73DACA",
      orderIndex: 0,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("blueprints").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("rules").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("widgets").get());
});
