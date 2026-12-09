//! Hardware-independent Home Assistant discovery and current probe state.

use crate::probes::diagnostics::{Diagnostics, ReadFailure};
use crate::probes::{MonitoredProbe, Rom};
use serde_json::{Value, json};
use std::collections::BTreeSet;

pub const CONTROL_PROBE_SET: &str = "therment/therment-01/control_probe/set";
pub const CONTROL_PROBE_STATE: &str = "therment/therment-01/control_probe/state";
pub const CONTROL_PROBE_DISCOVERY: &str = "homeassistant/select/therment-01-control-probe/config";
pub const PROBES_STATE: &str = "therment/therment-01/probes/state";
pub const PROBES_STATUS_STATE: &str = "therment/therment-01/probes/status";
pub const PROBES_DIAGNOSTICS: &str = "therment/therment-01/probes/diagnostics";
pub const BUS_DIAGNOSTICS_DISCOVERY: &str =
    "homeassistant/sensor/therment-01-probe-failed-cycles/config";
const AVAILABILITY: &str = "therment/therment-01/availability";

pub fn bus_diagnostics_discovery() -> Value {
    json!({
        "name": "Probe failed cycles",
        "unique_id": "therment-01-probe-failed-cycles",
        "device": {"identifiers": ["therment-01"]},
        "entity_category": "diagnostic",
        "state_class": "total_increasing",
        "state_topic": PROBES_DIAGNOSTICS,
        "value_template": "{{ value_json.failed_cycles }}",
        "json_attributes_topic": PROBES_DIAGNOSTICS,
        "json_attributes_template": "{{ {'firmware_version': value_json.firmware_version, 'uptime_s': value_json.uptime_s, 'cycles': value_json.cycles, 'cycle_duration_ms': value_json.cycle_duration_ms, 'current_error': value_json.current_error, 'last_error': value_json.last_error, 'last_error_uptime_s': value_json.last_error_uptime_s, 'events': value_json.events} | tojson }}",
        "availability_topic": AVAILABILITY,
        "icon": "mdi:alert-circle-outline",
        "qos": 1,
    })
}

pub fn probe_diagnostics_discovery_topic(rom: Rom) -> String {
    format!("homeassistant/sensor/therment-01-probe-{rom}-failures/config")
}

pub fn probe_diagnostics_discovery(rom: Rom) -> Value {
    json!({
        "name": format!("Probe {rom} failed readings"),
        "unique_id": format!("therment-01-probe-{rom}-failures"),
        "device": {"identifiers": ["therment-01"]},
        "entity_category": "diagnostic",
        "state_class": "total_increasing",
        "state_topic": PROBES_DIAGNOSTICS,
        "value_template": format!("{{{{ value_json.probes.get('{rom}', {{}}).get('failures') }}}}"),
        "json_attributes_topic": PROBES_DIAGNOSTICS,
        "json_attributes_template": format!("{{{{ value_json.probes.get('{rom}', {{}}) | tojson }}}}"),
        "availability_mode": "all",
        "availability": [
            {"topic": AVAILABILITY},
            {"topic": PROBES_DIAGNOSTICS,
             "value_template": format!("{{{{ 'online' if '{rom}' in value_json.probes else 'offline' }}}}")},
        ],
        "icon": "mdi:alert-circle-outline",
        "qos": 1,
    })
}

pub fn diagnostics_state(
    diagnostics: &Diagnostics,
    readings: &[MonitoredProbe],
    version: &str,
) -> Value {
    let error = |reason: Option<ReadFailure>| reason.map(ReadFailure::as_str);
    let events: serde_json::Map<_, _> = ReadFailure::ALL
        .into_iter()
        .map(|reason| {
            (
                reason.as_str().into(),
                json!(diagnostics.events[reason as usize]),
            )
        })
        .collect();
    let probes: serde_json::Map<_, _> = diagnostics
        .probes
        .iter()
        .filter_map(|probe| {
            let reading = readings.iter().find(|r| r.rom == probe.rom)?;
            Some((
                probe.rom.to_string(),
                json!({
                    "successes": probe.successes,
                    "failures": probe.failures,
                    "consecutive_failures": reading.consecutive_failures,
                    "detected": reading.detected,
                    "health": reading.health.as_str(),
                    "current_error": error(probe.current_error),
                    "last_error": error(probe.last_error),
                    "last_error_uptime_s": probe.last_error_uptime_s,
                    "last_success_uptime_s": probe.last_success_uptime_s,
                }),
            ))
        })
        .collect();
    json!({
        "schema_version": 1,
        "firmware_version": version,
        "counter_scope": "boot",
        "uptime_s": diagnostics.uptime_s,
        "cycle_duration_ms": diagnostics.cycle_duration_ms,
        "cycles": diagnostics.cycles,
        "failed_cycles": diagnostics.failed_cycles,
        "current_error": error(diagnostics.current_error),
        "last_error": error(diagnostics.last_error),
        "last_error_uptime_s": diagnostics.last_error_uptime_s,
        "events": events,
        "probes": probes,
    })
}

pub fn control_probe_state(selected: Option<Rom>) -> String {
    selected.map_or_else(|| "None".into(), |rom| rom.to_string())
}

pub fn control_probe_discovery(probes: &[MonitoredProbe], selected: Option<Rom>) -> Value {
    let roms: BTreeSet<_> = probes
        .iter()
        .filter(|probe| probe.detected)
        .map(|probe| probe.rom)
        .chain(selected)
        .collect();
    let options: Vec<_> = std::iter::once("None".to_owned())
        .chain(roms.into_iter().map(|rom| rom.to_string()))
        .collect();
    json!({
        "name": "Control probe",
        "unique_id": "therment-01-control-probe",
        "device": {"identifiers": ["therment-01"]},
        "entity_category": "config",
        "command_topic": CONTROL_PROBE_SET,
        "state_topic": CONTROL_PROBE_STATE,
        "availability_topic": AVAILABILITY,
        "options": options,
        "qos": 1,
        "retain": false,
        "optimistic": false,
    })
}

pub fn probe_discovery_topic(rom: Rom) -> String {
    format!("homeassistant/sensor/therment-01-probe-{rom}-temperature/config")
}

pub fn probe_discovery(rom: Rom) -> Value {
    json!({
        "name": format!("Probe {rom} temperature"),
        "unique_id": format!("therment-01-probe-{rom}-temperature"),
        "device": {"identifiers": ["therment-01"]},
        "device_class": "temperature",
        "state_class": "measurement",
        "unit_of_measurement": "°C",
        "state_topic": PROBES_STATE,
        "value_template": format!("{{{{ value_json.get('{rom}') | default(none) }}}}"),
        "availability_mode": "all",
        "availability": [
            {"topic": AVAILABILITY},
            {
                "topic": PROBES_STATE,
                "value_template": format!("{{{{ 'online' if value_json.get('{rom}') is number else 'offline' }}}}"),
            },
        ],
        "qos": 1,
    })
}

pub fn probe_status_discovery_topic(rom: Rom) -> String {
    format!("homeassistant/sensor/therment-01-probe-{rom}-status/config")
}

pub fn probe_status_discovery(rom: Rom) -> Value {
    json!({
        "name": format!("Probe {rom} status"),
        "unique_id": format!("therment-01-probe-{rom}-status"),
        "device": {"identifiers": ["therment-01"]},
        "entity_category": "diagnostic",
        "state_topic": PROBES_STATUS_STATE,
        "value_template": format!("{{{{ value_json.get('{rom}') | default('unknown') }}}}"),
        "availability_topic": AVAILABILITY,
        "qos": 1,
    })
}

/// Replace the whole retained map: absent ROMs must not keep an old reading.
pub fn probe_state(probes: &[MonitoredProbe]) -> Value {
    Value::Object(
        probes
            .iter()
            .map(|probe| {
                let temperature = probe
                    .temperature
                    .filter(|value| value.is_finite() && (-55.0..=125.0).contains(value));
                (probe.rom.to_string(), json!(temperature))
            })
            .collect(),
    )
}

pub fn probe_status_state(probes: &[MonitoredProbe]) -> Value {
    Value::Object(
        probes
            .iter()
            .map(|probe| (probe.rom.to_string(), json!(probe.health.as_str())))
            .collect(),
    )
}

pub fn control_probe_health(selected: Option<Rom>, probes: &[MonitoredProbe]) -> &'static str {
    selected
        .and_then(|rom| probes.iter().find(|probe| probe.rom == rom))
        .map_or("error", |probe| probe.health.as_str())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::probes::ProbeHealth;

    fn probe(id: u8, temperature: Option<f32>) -> MonitoredProbe {
        MonitoredProbe {
            rom: Rom([0x28, id, 0xab, 0, 0, 0, 0, 0xcd]),
            temperature,
            consecutive_failures: 0,
            health: if temperature.is_some() {
                ProbeHealth::Ok
            } else {
                ProbeHealth::Stale
            },
            detected: true,
        }
    }

    #[test]
    fn diagnostic_payload_distinguishes_stale_reading_from_current_success() {
        let mut reading = probe(1, Some(20.0));
        reading.health = ProbeHealth::Stale;
        reading.consecutive_failures = 1;
        let mut cycle = crate::probes::diagnostics::SampleDiagnostics::default();
        cycle.fail_probe(reading.rom, ReadFailure::ScratchpadCrc);
        let mut totals = Diagnostics::default();
        totals.update(&cycle, &[reading], 16, 802);
        let payload = diagnostics_state(&totals, &[reading], "test-release");
        assert_eq!(payload["schema_version"], 1);
        assert_eq!(payload["counter_scope"], "boot");
        assert_eq!(payload["firmware_version"], "test-release");
        assert_eq!(payload["failed_cycles"], 1);
        assert_eq!(payload["events"]["scratchpad_crc"], 1);
        let rom = reading.rom.to_string();
        assert_eq!(payload["probes"][&rom]["current_error"], "scratchpad_crc");
        assert_eq!(payload["probes"][&rom]["failures"], 1);
        assert_eq!(
            payload["probes"][&rom]["last_success_uptime_s"],
            Value::Null
        );
        assert_eq!(payload["probes"][&rom]["consecutive_failures"], 1);
        assert_eq!(probe_state(&[reading])[&rom], 20.0);

        reading.health = ProbeHealth::Ok;
        reading.consecutive_failures = 0;
        totals.update(&Default::default(), &[reading], 32, 805);
        let payload = diagnostics_state(&totals, &[reading], "test-release");
        assert_eq!(payload["current_error"], Value::Null);
        assert_eq!(payload["last_error"], "scratchpad_crc");
        assert_eq!(payload["probes"][&rom]["current_error"], Value::Null);
        assert_eq!(payload["probes"][&rom]["successes"], 1);
        assert_eq!(payload["probes"][&rom]["last_error_uptime_s"], 16);
        assert_eq!(payload["probes"][&rom]["last_success_uptime_s"], 32);
        assert_eq!(payload["failed_cycles"], 1);
        assert_eq!(payload["cycles"], 2);
    }

    #[test]
    fn diagnostic_discovery_has_stable_ids_boot_counters_and_missing_safe_attributes() {
        let rom = probe(1, None).rom;
        let config = probe_diagnostics_discovery(rom);
        assert_eq!(
            config["unique_id"],
            format!("therment-01-probe-{rom}-failures")
        );
        assert_eq!(config["entity_category"], "diagnostic");
        assert_eq!(config["state_class"], "total_increasing");
        assert_eq!(config["state_topic"], PROBES_DIAGNOSTICS);
        assert_eq!(config["json_attributes_topic"], PROBES_DIAGNOSTICS);
        assert!(
            config["json_attributes_template"]
                .as_str()
                .unwrap()
                .contains("get(")
        );
        assert_eq!(config["availability"][0]["topic"], AVAILABILITY);
        assert_eq!(config["availability"][1]["topic"], PROBES_DIAGNOSTICS);
        assert_eq!(
            probe_diagnostics_discovery_topic(rom),
            format!("homeassistant/sensor/therment-01-probe-{rom}-failures/config")
        );
        let config = bus_diagnostics_discovery();
        assert_eq!(
            BUS_DIAGNOSTICS_DISCOVERY,
            "homeassistant/sensor/therment-01-probe-failed-cycles/config"
        );
        assert_eq!(config["value_template"], "{{ value_json.failed_cycles }}");
        assert_eq!(config["availability_topic"], AVAILABILITY);
        assert_eq!(config["entity_category"], "diagnostic");
        assert_eq!(config["state_class"], "total_increasing");
        let initial = diagnostics_state(&Diagnostics::default(), &[], "test");
        assert_eq!(initial["probes"], json!({}));
        assert_eq!(initial["last_error"], Value::Null);
        assert_eq!(initial["cycles"], 0);
    }

    #[test]
    fn selector_is_non_optimistic_config_with_sorted_canonical_options() {
        let first = probe(1, None);
        let second = probe(2, Some(20.0));
        let config = control_probe_discovery(&[second, first, second], Some(second.rom));
        assert_eq!(config["name"], "Control probe");
        assert_eq!(config["unique_id"], "therment-01-control-probe");
        assert_eq!(
            CONTROL_PROBE_DISCOVERY,
            "homeassistant/select/therment-01-control-probe/config"
        );
        assert_eq!(config["entity_category"], "config");
        assert_eq!(config["device"]["identifiers"], json!(["therment-01"]));
        assert_eq!(config["command_topic"], CONTROL_PROBE_SET);
        assert_eq!(config["state_topic"], CONTROL_PROBE_STATE);
        assert_eq!(config["availability_topic"], AVAILABILITY);
        assert_eq!(config["qos"], 1);
        assert_eq!(config["retain"], false);
        assert_eq!(config["optimistic"], false);
        assert_eq!(
            config["options"],
            json!(["None", "2801ab00000000cd", "2802ab00000000cd"])
        );
        assert_eq!(control_probe_state(Some(first.rom)), "2801ab00000000cd");
        // A new temperature does not change discovery.
        assert_eq!(
            config,
            control_probe_discovery(&[probe(2, None), probe(1, Some(30.0))], Some(second.rom))
        );
    }

    #[test]
    fn selector_keeps_saved_selection_even_without_detected_probes() {
        let selected = probe(2, None).rom;
        let expected = json!(["None", selected.to_string()]);
        assert_eq!(
            control_probe_discovery(&[], Some(selected))["options"],
            expected
        );
        assert_eq!(
            control_probe_discovery(&[], None)["options"],
            json!(["None"])
        );
        assert_eq!(control_probe_state(None), "None");
        assert_eq!(
            control_probe_discovery(&[probe(1, None)], Some(selected))["options"],
            json!(["None", probe(1, None).rom.to_string(), selected.to_string()])
        );
    }

    #[test]
    fn shared_state_contains_only_current_valid_readings_or_null() {
        let probes = [
            probe(1, Some(21.25)),
            probe(2, None),
            probe(3, Some(f32::NAN)),
            probe(4, Some(f32::INFINITY)),
            probe(5, Some(f32::NEG_INFINITY)),
            probe(6, Some(125.1)),
            probe(7, Some(-55.1)),
            probe(8, Some(-55.0)),
            probe(9, Some(125.0)),
        ];
        let state = probe_state(&probes);
        assert_eq!(state.as_object().unwrap().len(), probes.len());
        assert_eq!(state[probes[0].rom.to_string()], 21.25);
        for probe in &probes[1..7] {
            assert!(state[probe.rom.to_string()].is_null());
        }
        assert_eq!(state[probes[7].rom.to_string()], -55.0);
        assert_eq!(state[probes[8].rom.to_string()], 125.0);
        let removed = probe_state(&probes[1..]);
        assert!(removed.get(probes[0].rom.to_string()).is_none());
        assert_eq!(probe_state(&[]), json!({}));
        let encoded = serde_json::to_string(&state).unwrap();
        assert_eq!(serde_json::from_str::<Value>(&encoded).unwrap(), state);
    }

    #[test]
    fn replacement_probe_has_publishable_state_diagnostics_and_discovery() {
        let stable = probe(1, Some(20.0));
        let replaced = probe(2, Some(22.0));
        let replacement = probe(3, Some(23.0));
        let mut monitor = crate::probes::ProbeMonitor::new(None);
        let mut totals = Diagnostics::default();

        let first = [stable, replaced].map(|reading| crate::probes::Probe {
            rom: reading.rom,
            temperature: reading.temperature,
        });
        monitor.update(&first);
        totals.update(&Default::default(), monitor.readings(), 1, 780);

        let second = [stable, replacement].map(|reading| crate::probes::Probe {
            rom: reading.rom,
            temperature: reading.temperature,
        });
        monitor.update(&second);
        totals.update(&Default::default(), monitor.readings(), 16, 780);

        let rom = replacement.rom.to_string();
        let state = probe_state(monitor.readings());
        assert_eq!(state[&rom], 23.0);
        assert_eq!(probe_status_state(monitor.readings())[&rom], "ok");
        assert_eq!(
            probe_discovery_topic(replacement.rom),
            format!("homeassistant/sensor/therment-01-probe-{rom}-temperature/config")
        );
        assert_eq!(
            probe_discovery(replacement.rom)["unique_id"],
            format!("therment-01-probe-{rom}-temperature")
        );

        let diagnostics = diagnostics_state(&totals, monitor.readings(), "test-release");
        assert_eq!(diagnostics["probes"][&rom]["successes"], 1);
        assert_eq!(
            diagnostics["probes"][&replaced.rom.to_string()]["current_error"],
            "not_detected"
        );
        let selector = control_probe_discovery(monitor.readings(), None);
        assert!(
            selector["options"]
                .as_array()
                .unwrap()
                .contains(&json!(rom))
        );
    }

    #[test]
    fn sensor_discovery_uses_stable_rom_identity_and_missing_safe_templates() {
        let rom = probe(1, None).rom;
        let config = probe_discovery(rom);
        assert_eq!(
            probe_discovery_topic(rom),
            "homeassistant/sensor/therment-01-probe-2801ab00000000cd-temperature/config"
        );
        assert_eq!(
            config["unique_id"],
            "therment-01-probe-2801ab00000000cd-temperature"
        );
        assert_ne!(
            config["unique_id"],
            probe_discovery(probe(2, None).rom)["unique_id"]
        );
        assert_eq!(config["device_class"], "temperature");
        assert_eq!(config["unit_of_measurement"], "°C");
        assert_eq!(config["state_topic"], PROBES_STATE);
        assert_eq!(
            config["value_template"],
            "{{ value_json.get('2801ab00000000cd') | default(none) }}"
        );
        assert_eq!(config["availability_mode"], "all");
        assert_eq!(config["availability"][0]["topic"], AVAILABILITY);
        assert_eq!(config["availability"][1]["topic"], PROBES_STATE);
        assert_eq!(
            config["availability"][1]["value_template"],
            "{{ 'online' if value_json.get('2801ab00000000cd') is number else 'offline' }}"
        );
        // Unknown retained discoveries also read this map: no key means unavailable.
        assert!(probe_state(&[]).get(rom.to_string()).is_none());
        assert!(probe_state(&[probe(1, None)])[rom.to_string()].is_null());
    }

    #[test]
    fn status_entity_exposes_stale_and_fault_without_hiding_probe_health() {
        let rom = probe(1, Some(20.0)).rom;
        let mut stale = probe(1, Some(20.0));
        stale.health = ProbeHealth::Stale;
        stale.consecutive_failures = 4;
        let mut fault = probe(2, None);
        fault.health = ProbeHealth::Fault;
        fault.consecutive_failures = 5;
        let probes = [stale, fault];
        assert_eq!(probe_status_state(&probes)[rom.to_string()], "stale");
        assert_eq!(probe_status_state(&probes)[fault.rom.to_string()], "fault");
        assert_eq!(control_probe_health(Some(rom), &probes), "stale");
        assert_eq!(control_probe_health(None, &probes), "error");

        let config = probe_status_discovery(rom);
        assert_eq!(
            probe_status_discovery_topic(rom),
            "homeassistant/sensor/therment-01-probe-2801ab00000000cd-status/config"
        );
        assert_eq!(config["entity_category"], "diagnostic");
        assert_eq!(config["state_topic"], PROBES_STATUS_STATE);
    }
}
