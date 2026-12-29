//! 天气功能的数据模型（只包含结构，不做任何网络请求）。

use serde::{Deserialize, Serialize};

use crate::settings::Language;

/// 天气地点（Open-Meteo geocoding 结果；元数据可与同步/本地存储共用）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct WeatherLocation {
    /// Open-Meteo geocoding id。
    pub id: i64,
    pub name: String,
    /// 一级行政区（省/州）。
    pub admin1: String,
    pub country: String,
    pub latitude: f64,
    pub longitude: f64,
    /// IANA 时区名（如 `Asia/Shanghai`）。
    pub timezone: String,
}

impl WeatherLocation {
    /// 副标题：`admin1 · country`（去掉与名称/上一级重复的部分）。
    pub fn subtitle(&self) -> String {
        let mut parts: Vec<&str> = Vec::new();
        if !self.admin1.is_empty() && self.admin1 != self.name {
            parts.push(self.admin1.as_str());
        }
        if !self.country.is_empty() && self.country != self.admin1 {
            parts.push(self.country.as_str());
        }
        parts.join(" · ")
    }
}

/// 当前实况。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct CurrentWeather {
    pub time: String,
    pub temperature: f64,
    pub apparent_temperature: f64,
    /// 相对湿度（%）。
    pub humidity: i32,
    /// 降水量（mm）。
    pub precipitation: f64,
    /// WMO 天气代码。
    pub weather_code: i32,
    /// 风速（km/h）。
    pub wind_speed: f64,
    /// 风向（度，0–360）。
    pub wind_direction: i32,
    pub is_day: bool,
}

/// 逐小时预报项。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct HourlyWeather {
    pub time: String,
    pub temperature: f64,
    /// 降水概率（%）；数据源不提供时为 `None`。
    pub precipitation_probability: Option<i32>,
    pub weather_code: i32,
}

/// 逐日预报项。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct DailyWeather {
    /// 日期，`YYYY-MM-DD`。
    pub date: String,
    pub weather_code: i32,
    pub maximum_temperature: f64,
    pub minimum_temperature: f64,
    /// 降水概率（%）；数据源不提供时为 `None`。
    pub precipitation_probability: Option<i32>,
    /// 日出时间（数据源原始文案）。
    pub sunrise: String,
    pub sunset: String,
    /// 最大风速（km/h）。
    pub maximum_wind_speed: f64,
}

/// 某地点的完整天气快照（实况 + 逐小时 + 逐日）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct WeatherSnapshot {
    pub location: WeatherLocation,
    pub current: CurrentWeather,
    pub hourly: Vec<HourlyWeather>,
    pub daily: Vec<DailyWeather>,
    /// 抓取时间（Unix 毫秒）；0 表示占位/尚未抓取。
    pub fetched_at_ms: i64,
}

/// 天气预报数据源。取值与同步协议一致：
/// `automatic` / `openMeteo` / `metNorway` / `chinaMeteorologicalAdministration` /
/// `nationalMeteorologicalCenter`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum WeatherDataSource {
    #[default]
    Automatic,
    OpenMeteo,
    MetNorway,
    ChinaMeteorologicalAdministration,
    NationalMeteorologicalCenter,
}

impl WeatherDataSource {
    pub const ALL: [WeatherDataSource; 5] = [
        WeatherDataSource::Automatic,
        WeatherDataSource::OpenMeteo,
        WeatherDataSource::MetNorway,
        WeatherDataSource::ChinaMeteorologicalAdministration,
        WeatherDataSource::NationalMeteorologicalCenter,
    ];

    /// 稳定的存储/协议取值。
    pub fn code(self) -> &'static str {
        match self {
            WeatherDataSource::Automatic => "automatic",
            WeatherDataSource::OpenMeteo => "openMeteo",
            WeatherDataSource::MetNorway => "metNorway",
            WeatherDataSource::ChinaMeteorologicalAdministration => {
                "chinaMeteorologicalAdministration"
            }
            WeatherDataSource::NationalMeteorologicalCenter => "nationalMeteorologicalCenter",
        }
    }

    /// 从存储/协议取值解析；未知取值返回 `None`（调用方可回退默认）。
    pub fn from_code(raw: &str) -> Option<Self> {
        Self::ALL
            .into_iter()
            .find(|source| source.code() == raw.trim())
    }

    /// 展示名称。
    pub fn title(self, language: Language) -> &'static str {
        match (self, language) {
            (WeatherDataSource::Automatic, Language::Zh) => "自动",
            (WeatherDataSource::Automatic, Language::En) => "Automatic",
            (WeatherDataSource::OpenMeteo, _) => "Open-Meteo",
            (WeatherDataSource::MetNorway, _) => "MET Norway",
            (WeatherDataSource::ChinaMeteorologicalAdministration, Language::Zh) => "中国气象局",
            (WeatherDataSource::ChinaMeteorologicalAdministration, Language::En) => {
                "China Meteorological Administration"
            }
            (WeatherDataSource::NationalMeteorologicalCenter, Language::Zh) => "中央气象台",
            (WeatherDataSource::NationalMeteorologicalCenter, Language::En) => {
                "National Meteorological Center"
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_location() -> WeatherLocation {
        WeatherLocation {
            id: 1816670,
            name: "Beijing".into(),
            admin1: "Beijing".into(),
            country: "China".into(),
            latitude: 39.9075,
            longitude: 116.3972,
            timezone: "Asia/Shanghai".into(),
        }
    }

    #[test]
    fn location_subtitle_avoids_duplicates() {
        let location = sample_location();
        // admin1 与 name 相同 → 只显示 country。
        assert_eq!(location.subtitle(), "China");
        let location = WeatherLocation {
            name: "Hangzhou".into(),
            admin1: "Zhejiang".into(),
            country: "China".into(),
            ..sample_location()
        };
        assert_eq!(location.subtitle(), "Zhejiang · China");
        let empty = WeatherLocation::default();
        assert_eq!(empty.subtitle(), "");
        // admin1 等于 country 时不重复；城市国家（三级同名）副标题为空。
        let city_state = WeatherLocation {
            name: "Singapore".into(),
            admin1: "Singapore".into(),
            country: "Singapore".into(),
            ..sample_location()
        };
        assert_eq!(city_state.subtitle(), "");
        let hong_kong = WeatherLocation {
            name: "Hong Kong".into(),
            admin1: "Hong Kong".into(),
            country: "China".into(),
            ..sample_location()
        };
        assert_eq!(hong_kong.subtitle(), "China");
    }

    #[test]
    fn snapshot_round_trips_and_uses_camel_case() {
        let snapshot = WeatherSnapshot {
            location: sample_location(),
            current: CurrentWeather {
                time: "2026-12-28T11:00".into(),
                temperature: 2.5,
                apparent_temperature: 0.1,
                humidity: 45,
                precipitation: 0.0,
                weather_code: 1,
                wind_speed: 12.3,
                wind_direction: 315,
                is_day: true,
            },
            hourly: vec![HourlyWeather {
                time: "2026-12-28T11:00".into(),
                temperature: 2.5,
                precipitation_probability: Some(10),
                weather_code: 1,
            }],
            daily: vec![DailyWeather {
                date: "2026-12-28".into(),
                weather_code: 2,
                maximum_temperature: 5.0,
                minimum_temperature: -3.0,
                precipitation_probability: None,
                sunrise: "2026-12-28T07:35".into(),
                sunset: "2026-12-28T16:57".into(),
                maximum_wind_speed: 20.0,
            }],
            fetched_at_ms: 1_700_000_000_000,
        };
        let json = serde_json::to_string(&snapshot).unwrap();
        for expected in [
            "\"apparentTemperature\":0.1",
            "\"weatherCode\":1",
            "\"windDirection\":315",
            "\"precipitationProbability\":10",
            "\"maximumTemperature\":5.0",
            "\"minimumTemperature\":-3.0",
            "\"maximumWindSpeed\":20.0",
            "\"fetchedAtMs\":1700000000000",
            "\"latitude\":39.9075",
        ] {
            assert!(json.contains(expected), "missing {expected} in {json}");
        }
        let back: WeatherSnapshot = serde_json::from_str(&json).unwrap();
        assert_eq!(back, snapshot);

        // 所有字段都有默认值：空对象可读，缺失字段为默认。
        let empty: WeatherSnapshot = serde_json::from_str("{}").unwrap();
        assert_eq!(empty, WeatherSnapshot::default());
        let partial: WeatherSnapshot =
            serde_json::from_str(r#"{"location":{"name":"X"},"current":{"temperature":1.0},"future":1}"#)
                .unwrap();
        assert_eq!(partial.location.name, "X");
        assert_eq!(partial.location.id, 0);
        assert_eq!(partial.current.temperature, 1.0);
        assert!(!partial.current.is_day);
        assert!(partial.hourly.is_empty());
        assert_eq!(partial.fetched_at_ms, 0);
    }

    #[test]
    fn data_source_codes_match_protocol() {
        assert_eq!(WeatherDataSource::default(), WeatherDataSource::Automatic);
        let expected = [
            (WeatherDataSource::Automatic, "automatic"),
            (WeatherDataSource::OpenMeteo, "openMeteo"),
            (WeatherDataSource::MetNorway, "metNorway"),
            (
                WeatherDataSource::ChinaMeteorologicalAdministration,
                "chinaMeteorologicalAdministration",
            ),
            (
                WeatherDataSource::NationalMeteorologicalCenter,
                "nationalMeteorologicalCenter",
            ),
        ];
        for (source, code) in expected {
            assert_eq!(source.code(), code);
            assert_eq!(WeatherDataSource::from_code(code), Some(source));
            assert_eq!(serde_json::to_string(&source).unwrap(), format!("\"{code}\""));
            assert_eq!(
                serde_json::from_str::<WeatherDataSource>(&format!("\"{code}\"")).unwrap(),
                source
            );
            assert!(!source.title(Language::Zh).is_empty());
            assert!(!source.title(Language::En).is_empty());
        }
        assert_eq!(WeatherDataSource::from_code("unknown"), None);
        assert_eq!(WeatherDataSource::from_code(" openMeteo "), Some(WeatherDataSource::OpenMeteo));
        assert!(serde_json::from_str::<WeatherDataSource>("\"unknown\"").is_err());
    }
}
