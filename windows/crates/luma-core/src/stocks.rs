//! 股票功能的数据模型（只包含结构，不做任何网络请求）。
//!
//! 自选元数据（[`StockWatchItem`]）是可以同步/持久化的权威数据；行情快照（[`StockQuote`]）
//! 与走势点（[`StockPoint`]）由界面层自行拉取并缓存。

use serde::{Deserialize, Serialize};

/// 自选股条目（自选列表元数据）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct StockWatchItem {
    /// canonical 代码（如 `0700.HK`），也是自选记录的唯一标识。
    pub symbol: String,
    /// 行情源内部使用的代码（如 `hk00700`）。
    pub provider_code: String,
    /// 展示名称（如 `腾讯控股`）。
    pub name: String,
    /// 市场名称（如 `港股`）。
    pub market_name: String,
    /// 币种（如 `HKD`）。
    pub currency: String,
}

impl StockWatchItem {
    pub fn new(
        symbol: impl Into<String>,
        provider_code: impl Into<String>,
        name: impl Into<String>,
        market_name: impl Into<String>,
        currency: impl Into<String>,
    ) -> Self {
        Self {
            symbol: symbol.into(),
            provider_code: provider_code.into(),
            name: name.into(),
            market_name: market_name.into(),
            currency: currency.into(),
        }
    }

    /// 尚未拉到真实行情时的零值占位快照（`fetched_at_ms == 0`，名称回退为代码）。
    pub fn placeholder_quote(&self) -> StockQuote {
        StockQuote::placeholder(self)
    }
}

/// 单根 K 线 / 走势点；`date` 为数据源原始标签（如 `2025-12-10`、`20251209 0930`）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct StockPoint {
    pub date: String,
    pub close: f64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub open: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub high: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub low: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub volume: Option<f64>,
}

impl StockPoint {
    /// 是否带完整的开/高/低价（可画蜡烛图）。
    pub fn has_ohlc(&self) -> bool {
        self.open.is_some() && self.high.is_some() && self.low.is_some()
    }
}

/// 行情快照（界面展示用；`fetched_at_ms == 0` 表示尚未拉到真实行情的占位快照）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
pub struct StockQuote {
    pub symbol: String,
    pub name: String,
    pub price: f64,
    /// 相对昨收的涨跌额。
    pub change: f64,
    /// 涨跌幅（百分比数值，如 `1.23` 表示 +1.23%）。
    pub change_percent: f64,
    pub previous_close: f64,
    pub open: f64,
    pub high: f64,
    pub low: f64,
    pub volume: f64,
    /// 行情时间（数据源原始文案）。
    pub quote_time: String,
    /// 抓取时间（Unix 毫秒）；0 表示占位。
    pub fetched_at_ms: i64,
}

impl StockQuote {
    /// 是否上涨（持平视为上涨）。
    pub fn is_rising(&self) -> bool {
        self.change >= 0.0
    }

    /// 日内振幅百分比：`(high - low) / previous_close * 100`；昨收为 0 时返回 0。
    pub fn amplitude_percent(&self) -> f64 {
        if self.previous_close == 0.0 {
            0.0
        } else {
            (self.high - self.low) / self.previous_close * 100.0
        }
    }

    /// 开盘相对昨收的涨跌幅（百分比）；昨收为 0 时返回 0。
    pub fn open_change_percent(&self) -> f64 {
        if self.previous_close == 0.0 {
            0.0
        } else {
            (self.open - self.previous_close) / self.previous_close * 100.0
        }
    }

    /// 现价在日内高低区间中的位置（0.0–1.0）；高低相等（无区间）时返回 `None`。
    pub fn day_position(&self) -> Option<f64> {
        if self.high <= self.low {
            return None;
        }
        Some(((self.price - self.low) / (self.high - self.low)).clamp(0.0, 1.0))
    }

    /// 由自选条目生成零值占位快照。
    pub fn placeholder(item: &StockWatchItem) -> Self {
        Self {
            symbol: item.symbol.clone(),
            name: if item.name.is_empty() {
                item.symbol.clone()
            } else {
                item.name.clone()
            },
            ..Self::default()
        }
    }
}

/// `Quote` 是 [`StockQuote`] 的别名，方便按功能命名引用。
pub type Quote = StockQuote;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn watch_item_serde_is_camel_case_and_lenient() {
        let item = StockWatchItem::new("0700.HK", "hk00700", "腾讯控股", "港股", "HKD");
        let json = serde_json::to_string(&item).unwrap();
        assert!(json.contains("\"providerCode\":\"hk00700\""), "{json}");
        assert!(json.contains("\"marketName\":\"港股\""), "{json}");
        assert_eq!(serde_json::from_str::<StockWatchItem>(&json).unwrap(), item);

        // 缺失字段回落默认值，未知字段忽略。
        let partial: StockWatchItem =
            serde_json::from_str(r#"{"symbol":"AAPL","extra":1}"#).unwrap();
        assert_eq!(partial.symbol, "AAPL");
        assert_eq!(partial.provider_code, "");
        assert_eq!(partial.currency, "");
        assert_eq!(partial.name, "");
    }

    #[test]
    fn placeholder_quote_is_zeroed_and_uses_symbol_fallback() {
        let item = StockWatchItem::new("0700.HK", "hk00700", "", "港股", "HKD");
        let quote = item.placeholder_quote();
        assert_eq!(quote, StockQuote::placeholder(&item));
        assert_eq!(quote.symbol, "0700.HK");
        assert_eq!(quote.name, "0700.HK");
        assert_eq!(quote.price, 0.0);
        assert_eq!(quote.fetched_at_ms, 0);
        assert_eq!(quote.quote_time, "");
        assert!(quote.is_rising());

        let named = StockWatchItem::new("AAPL", "usAAPL", "Apple", "美股", "USD");
        assert_eq!(StockQuote::placeholder(&named).name, "Apple");
        assert_eq!(Quote::placeholder(&named), StockQuote::placeholder(&named));
    }

    #[test]
    fn quote_derived_metrics() {
        let quote = StockQuote {
            symbol: "0700.HK".into(),
            name: "腾讯控股".into(),
            price: 110.0,
            change: 5.0,
            change_percent: 4.76,
            previous_close: 105.0,
            open: 107.5,
            high: 115.0,
            low: 100.0,
            volume: 1_000_000.0,
            quote_time: "2026-12-28 11:17".into(),
            fetched_at_ms: 1_700_000_000_000,
        };
        assert!(quote.is_rising());
        assert!((quote.amplitude_percent() - (15.0 / 105.0 * 100.0)).abs() < 1e-9);
        assert!((quote.open_change_percent() - (2.5 / 105.0 * 100.0)).abs() < 1e-9);
        assert!((quote.day_position().unwrap() - (10.0 / 15.0)).abs() < 1e-9);

        let falling = StockQuote {
            change: -1.0,
            price: 99.0,
            high: 100.0,
            low: 100.0,
            ..quote.clone()
        };
        assert!(!falling.is_rising());
        assert_eq!(falling.day_position(), None);

        let zero_close = StockQuote {
            previous_close: 0.0,
            ..quote.clone()
        };
        assert_eq!(zero_close.amplitude_percent(), 0.0);
        assert_eq!(zero_close.open_change_percent(), 0.0);

        // 现价超出高低区间时夹到 0..=1。
        let outside = StockQuote {
            price: 200.0,
            ..quote
        };
        assert_eq!(outside.day_position(), Some(1.0));
    }

    #[test]
    fn quote_serde_round_trips_and_ignores_unknown_fields() {
        let quote = StockQuote {
            symbol: "AAPL".into(),
            name: "Apple".into(),
            price: 200.5,
            change: 1.5,
            change_percent: 0.75,
            previous_close: 199.0,
            open: 199.5,
            high: 201.0,
            low: 198.0,
            volume: 100.0,
            quote_time: "2026-12-28".into(),
            fetched_at_ms: 42,
        };
        let json = serde_json::to_string(&quote).unwrap();
        assert!(json.contains("\"changePercent\":0.75"), "{json}");
        assert!(json.contains("\"previousClose\":199.0"), "{json}");
        assert!(json.contains("\"fetchedAtMs\":42"), "{json}");
        assert_eq!(serde_json::from_str::<StockQuote>(&json).unwrap(), quote);

        let partial: StockQuote = serde_json::from_str(r#"{"symbol":"X","future":true}"#).unwrap();
        assert_eq!(partial.symbol, "X");
        assert_eq!(partial.price, 0.0);
    }

    #[test]
    fn stock_point_optional_ohlc() {
        let point = StockPoint {
            date: "2025-12-10".into(),
            close: 10.5,
            open: Some(10.0),
            high: Some(10.8),
            low: Some(9.9),
            volume: Some(1234.0),
        };
        assert!(point.has_ohlc());
        let json = serde_json::to_string(&point).unwrap();
        assert!(json.contains("\"open\":10.0"), "{json}");
        assert_eq!(serde_json::from_str::<StockPoint>(&json).unwrap(), point);

        let simple = StockPoint {
            date: "2025-12-10".into(),
            close: 10.5,
            ..StockPoint::default()
        };
        assert!(!simple.has_ohlc());
        let json = serde_json::to_string(&simple).unwrap();
        assert!(!json.contains("open"), "{json}");
        assert_eq!(serde_json::from_str::<StockPoint>(&json).unwrap(), simple);
    }
}
