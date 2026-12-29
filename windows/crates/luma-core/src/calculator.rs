//! 安全算术表达式求值：递归下降解析，不使用 `eval`，任何输入都不会 panic。
//!
//! 支持：
//! - 二元运算 `+ - * / % ^`（`^` 右结合，`%` 为取余而非百分比）
//! - 一元 `+` / `-`，括号
//! - 常量 `pi`、`e`、`tau`
//! - 函数：`sqrt` `cbrt` `abs` `sin` `cos` `tan` `asin` `acos` `atan` `sinh` `cosh` `tanh`
//!   `exp` `ln` `log`（1 个参数为常用对数，2 个参数为任意底）`log2` `log10`
//!   `floor` `ceil` `round` `trunc` `min` `max` `pow`
//! - 科学计数法（`1e-3`）、全角数字/运算符、`×` `÷` `−` `π`
//!
//! 运算符优先级（从低到高）：加减 < 乘除余 < 一元正负 < 乘方。因此 `-2^2 == -4`、`2^-2 == 0.25`。
//! 不支持隐式乘法：`2pi`、`2(3)` 会报错，需要写成 `2*pi`、`2*(3)`。

use std::fmt;

use crate::settings::Language;

/// 表达式最大嵌套深度（括号、函数调用、一元符号与连续乘方都会计入）。
const MAX_DEPTH: usize = 128;

/// 求值错误；`message(language)` 提供中英文文案，`Display` 默认中文。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CalcError {
    /// 输入为空或只有空白。
    EmptyExpression,
    /// 出现不认识的字符（如 `@`、`#`）。
    UnexpectedCharacter(char),
    /// 语法上无法继续解析（多余内容、空括号、多余运算符等）。
    UnexpectedToken(String),
    /// 表达式在需要操作数的位置结束（如 `1+`）。
    IncompleteExpression,
    /// 缺少右括号。
    MissingClosingParen,
    /// 不是已知常量也不是函数调用的标识符。
    UnknownIdentifier(String),
    /// 未知函数名。
    UnknownFunction(String),
    /// 函数参数个数不对。
    WrongArgumentCount {
        name: String,
        expected: &'static str,
        actual: usize,
    },
    /// 除数为零（`/`）。
    DivisionByZero,
    /// 取余的除数为零（`%`）。
    ModuloByZero,
    /// 函数参数超出定义域（如 `sqrt(-1)`、`ln(0)`、`asin(2)`）。
    MathDomain { function: String },
    /// 数字字面量无法解析或溢出（如 `1e999`、`.`）。
    InvalidNumber(String),
    /// 结果不是有限数（如 `0^-1`、`1e308*10`）。
    NonFiniteResult,
    /// 嵌套超过 [`MAX_DEPTH`] 层。
    ExpressionTooDeep,
}

impl CalcError {
    /// 本地化错误文案。
    pub fn message(&self, language: Language) -> String {
        match (self, language) {
            (CalcError::EmptyExpression, Language::Zh) => "请输入算式".to_string(),
            (CalcError::EmptyExpression, Language::En) => "Enter an expression".to_string(),
            (CalcError::UnexpectedCharacter(c), Language::Zh) => format!("无法识别字符：{c}"),
            (CalcError::UnexpectedCharacter(c), Language::En) => format!("Unexpected character: {c}"),
            (CalcError::UnexpectedToken(token), Language::Zh) => format!("无法解析：{token}"),
            (CalcError::UnexpectedToken(token), Language::En) => format!("Cannot parse: {token}"),
            (CalcError::IncompleteExpression, Language::Zh) => "表达式不完整".to_string(),
            (CalcError::IncompleteExpression, Language::En) => "Incomplete expression".to_string(),
            (CalcError::MissingClosingParen, Language::Zh) => "缺少右括号".to_string(),
            (CalcError::MissingClosingParen, Language::En) => "Missing closing parenthesis".to_string(),
            (CalcError::UnknownIdentifier(name), Language::Zh) => format!("未知的常量：{name}"),
            (CalcError::UnknownIdentifier(name), Language::En) => format!("Unknown constant: {name}"),
            (CalcError::UnknownFunction(name), Language::Zh) => format!("未知的函数：{name}"),
            (CalcError::UnknownFunction(name), Language::En) => format!("Unknown function: {name}"),
            (CalcError::WrongArgumentCount { name, expected, actual }, Language::Zh) => {
                format!("函数 {name} 需要 {expected} 个参数，实际给了 {actual} 个")
            }
            (CalcError::WrongArgumentCount { name, expected, actual }, Language::En) => {
                format!("Function {name} expects {expected} argument(s), got {actual}")
            }
            (CalcError::DivisionByZero, Language::Zh) => "不能除以零".to_string(),
            (CalcError::DivisionByZero, Language::En) => "Cannot divide by zero".to_string(),
            (CalcError::ModuloByZero, Language::Zh) => "不能对零取余".to_string(),
            (CalcError::ModuloByZero, Language::En) => "Cannot take a remainder by zero".to_string(),
            (CalcError::MathDomain { function }, Language::Zh) => {
                format!("函数 {function} 的参数超出定义域")
            }
            (CalcError::MathDomain { function }, Language::En) => {
                format!("Argument out of range for {function}")
            }
            (CalcError::InvalidNumber(literal), Language::Zh) => format!("无效的数字：{literal}"),
            (CalcError::InvalidNumber(literal), Language::En) => format!("Invalid number: {literal}"),
            (CalcError::NonFiniteResult, Language::Zh) => "结果超出可表示范围".to_string(),
            (CalcError::NonFiniteResult, Language::En) => "Result is out of range".to_string(),
            (CalcError::ExpressionTooDeep, Language::Zh) => "表达式嵌套过深".to_string(),
            (CalcError::ExpressionTooDeep, Language::En) => {
                "Expression is nested too deeply".to_string()
            }
        }
    }
}

impl fmt::Display for CalcError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message(Language::Zh))
    }
}

impl std::error::Error for CalcError {}

/// 计算算术表达式。成功返回有限 `f64`；任何语法、定义域或数值问题都返回 [`CalcError`]。
pub fn evaluate(expression: &str) -> Result<f64, CalcError> {
    let normalized = normalize_input(expression);
    let chars: Vec<char> = normalized.chars().collect();
    let mut parser = Parser {
        chars,
        pos: 0,
        depth: 0,
    };
    parser.skip_whitespace();
    if parser.at_end() {
        return Err(CalcError::EmptyExpression);
    }
    let value = parser.parse_expression()?;
    parser.skip_whitespace();
    if !parser.at_end() {
        return Err(CalcError::UnexpectedToken(parser.remaining_snippet()));
    }
    if !value.is_finite() {
        return Err(CalcError::NonFiniteResult);
    }
    Ok(value)
}

/// 把计算结果格式化为适合输入框展示的文本：
/// - 整数原样输出（不显示 `.0`）；
/// - 其他值按约 10 位有效数字输出，去掉尾随零（类似 `%.10g`：`0.1+0.2` → `0.3`）；
/// - `NaN` / `inf` / `-inf` 原样输出（`evaluate` 本身不会返回它们）。
pub fn format_number(value: f64) -> String {
    if value.is_nan() {
        return "NaN".to_string();
    }
    if value == f64::INFINITY {
        return "inf".to_string();
    }
    if value == f64::NEG_INFINITY {
        return "-inf".to_string();
    }
    if value == 0.0 {
        // 同时覆盖 -0.0。
        return "0".to_string();
    }
    // i64 可精确表示的整数范围；2^63 本身不可由 i64 表示，用严格小于。
    const I64_LIMIT: f64 = 9_223_372_036_854_775_808.0;
    if value.fract() == 0.0 && value.abs() < I64_LIMIT {
        return format!("{}", value as i64);
    }
    format_general(value, 10)
}

/// 类 `%.{precision}g` 的格式化：按有效数字四舍五入，去掉尾随零，过大/过小转科学计数法。
fn format_general(value: f64, precision: usize) -> String {
    let precision = precision.max(1);
    let sign_prefix = if value.is_sign_negative() { "-" } else { "" };
    let magnitude = value.abs();

    let scientific = format!("{:.*e}", precision - 1, magnitude);
    let (mantissa, exponent_text) = scientific.split_once('e').unwrap_or((&scientific, "0"));
    let exponent: i32 = exponent_text.parse().unwrap_or(0);
    let raw_digits: String = mantissa.chars().filter(|c| c.is_ascii_digit()).collect();
    let trimmed = raw_digits.trim_end_matches('0');
    let digits = if trimmed.is_empty() { "0" } else { trimmed };

    if exponent < -4 || exponent >= precision as i32 {
        let first = &digits[..1];
        let rest = &digits[1..];
        let sign = if exponent < 0 { '-' } else { '+' };
        let exp_size = exponent.unsigned_abs();
        // 与 C 的 %g 一致：指数至少两位（1e-05、1e+20）。
        let exp_text = if exp_size < 10 {
            format!("{sign}0{exp_size}")
        } else {
            format!("{sign}{exp_size}")
        };
        if rest.is_empty() {
            format!("{sign_prefix}{first}e{exp_text}")
        } else {
            format!("{sign_prefix}{first}.{rest}e{exp_text}")
        }
    } else if exponent >= 0 {
        let integer_len = exponent as usize + 1;
        let digit_chars: Vec<char> = digits.chars().collect();
        let mut integer_part = String::new();
        let mut fraction_part = String::new();
        for (index, digit) in digit_chars.iter().enumerate() {
            if index < integer_len {
                integer_part.push(*digit);
            } else {
                fraction_part.push(*digit);
            }
        }
        while integer_part.len() < integer_len {
            integer_part.push('0');
        }
        if fraction_part.is_empty() {
            format!("{sign_prefix}{integer_part}")
        } else {
            format!("{sign_prefix}{integer_part}.{fraction_part}")
        }
    } else {
        let zeros = (-exponent - 1) as usize;
        let mut out = String::from(sign_prefix);
        out.push_str("0.");
        for _ in 0..zeros {
            out.push('0');
        }
        out.push_str(digits);
        out
    }
}

/// 把常见中文输入法/数学符号与全角字符归一化为 ASCII 运算符与函数名。
fn normalize_input(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        match ch {
            '×' => out.push('*'),
            '÷' => out.push('/'),
            '−' | '–' => out.push('-'),
            'π' | 'Π' => out.push_str("pi"),
            '（' => out.push('('),
            '）' => out.push(')'),
            '，' => out.push(','),
            '　' => out.push(' '),
            // 全角 ASCII 区（！..～）映射回半角；映射失败时保留原字符。
            '！'..='～' => {
                let half = char::from_u32(ch as u32 - 0xFEE0).unwrap_or(ch);
                out.push(half);
            }
            _ => out.push(ch),
        }
    }
    out
}

struct Parser {
    chars: Vec<char>,
    pos: usize,
    depth: usize,
}

impl Parser {
    fn at_end(&self) -> bool {
        self.pos >= self.chars.len()
    }

    fn peek(&self) -> Option<char> {
        self.chars.get(self.pos).copied()
    }

    fn skip_whitespace(&mut self) {
        while let Some(ch) = self.peek() {
            if ch.is_whitespace() {
                self.pos += 1;
            } else {
                break;
            }
        }
    }

    /// 从当前位置截取一小段剩余输入，仅用于错误提示。
    fn remaining_snippet(&self) -> String {
        let end = (self.pos + 16).min(self.chars.len());
        let mut snippet: String = self.chars[self.pos..end].iter().collect();
        snippet = snippet.trim().to_string();
        if self.chars.len() > end {
            snippet.push('…');
        }
        snippet
    }

    fn parse_expression(&mut self) -> Result<f64, CalcError> {
        let mut value = self.parse_term()?;
        loop {
            self.skip_whitespace();
            match self.peek() {
                Some('+') => {
                    self.pos += 1;
                    value += self.parse_term()?;
                }
                Some('-') => {
                    self.pos += 1;
                    value -= self.parse_term()?;
                }
                _ => break,
            }
        }
        Ok(value)
    }

    fn parse_term(&mut self) -> Result<f64, CalcError> {
        let mut value = self.parse_unary()?;
        loop {
            self.skip_whitespace();
            match self.peek() {
                Some('*') => {
                    self.pos += 1;
                    value *= self.parse_unary()?;
                }
                Some('/') => {
                    self.pos += 1;
                    let divisor = self.parse_unary()?;
                    if divisor == 0.0 {
                        return Err(CalcError::DivisionByZero);
                    }
                    value /= divisor;
                }
                Some('%') => {
                    self.pos += 1;
                    let divisor = self.parse_unary()?;
                    if divisor == 0.0 {
                        return Err(CalcError::ModuloByZero);
                    }
                    value %= divisor;
                }
                _ => break,
            }
        }
        Ok(value)
    }

    /// 每次递归解析一元表达式都会计入嵌套深度，保证超深输入安全返回错误。
    fn parse_unary(&mut self) -> Result<f64, CalcError> {
        self.depth += 1;
        if self.depth > MAX_DEPTH {
            return Err(CalcError::ExpressionTooDeep);
        }
        let result = self.parse_unary_inner();
        self.depth -= 1;
        result
    }

    fn parse_unary_inner(&mut self) -> Result<f64, CalcError> {
        self.skip_whitespace();
        match self.peek() {
            Some('+') => {
                self.pos += 1;
                self.parse_unary()
            }
            Some('-') => {
                self.pos += 1;
                Ok(-self.parse_unary()?)
            }
            _ => self.parse_power(),
        }
    }

    fn parse_power(&mut self) -> Result<f64, CalcError> {
        let base = self.parse_primary()?;
        self.skip_whitespace();
        if self.peek() == Some('^') {
            self.pos += 1;
            // 右结合：2^3^2 == 2^(3^2)；同时允许 2^-2。
            let exponent = self.parse_unary()?;
            Ok(base.powf(exponent))
        } else {
            Ok(base)
        }
    }

    fn parse_primary(&mut self) -> Result<f64, CalcError> {
        self.skip_whitespace();
        match self.peek() {
            None => Err(CalcError::IncompleteExpression),
            Some('(') => {
                self.pos += 1;
                let value = self.parse_expression()?;
                self.skip_whitespace();
                match self.peek() {
                    Some(')') => {
                        self.pos += 1;
                        Ok(value)
                    }
                    None => Err(CalcError::MissingClosingParen),
                    Some(_) => Err(CalcError::UnexpectedToken(self.remaining_snippet())),
                }
            }
            Some(ch) if ch.is_ascii_digit() || ch == '.' => self.parse_number(),
            Some(ch) if ch.is_ascii_alphabetic() => self.parse_identifier_or_call(),
            Some(ch) if ch == ')' || ch == ',' => {
                Err(CalcError::UnexpectedToken(ch.to_string()))
            }
            Some(ch) => Err(CalcError::UnexpectedCharacter(ch)),
        }
    }

    fn parse_identifier_or_call(&mut self) -> Result<f64, CalcError> {
        let start = self.pos;
        while let Some(ch) = self.peek() {
            if ch.is_ascii_alphanumeric() {
                self.pos += 1;
            } else {
                break;
            }
        }
        let name: String = self.chars[start..self.pos]
            .iter()
            .map(|c| c.to_ascii_lowercase())
            .collect();

        self.skip_whitespace();
        if self.peek() == Some('(') {
            self.pos += 1;
            let arguments = self.parse_arguments()?;
            return apply_function(&name, &arguments);
        }
        match name.as_str() {
            "pi" => Ok(std::f64::consts::PI),
            "e" => Ok(std::f64::consts::E),
            "tau" => Ok(std::f64::consts::TAU),
            _ => Err(CalcError::UnknownIdentifier(name)),
        }
    }

    /// 已消费左括号；解析逗号分隔的参数列表并消费右括号。
    fn parse_arguments(&mut self) -> Result<Vec<f64>, CalcError> {
        let mut arguments = Vec::new();
        self.skip_whitespace();
        if self.peek() == Some(')') {
            self.pos += 1;
            return Ok(arguments);
        }
        loop {
            arguments.push(self.parse_expression()?);
            self.skip_whitespace();
            match self.peek() {
                Some(',') => {
                    self.pos += 1;
                }
                Some(')') => {
                    self.pos += 1;
                    return Ok(arguments);
                }
                None => return Err(CalcError::MissingClosingParen),
                Some(_) => return Err(CalcError::UnexpectedToken(self.remaining_snippet())),
            }
        }
    }

    fn parse_number(&mut self) -> Result<f64, CalcError> {
        let start = self.pos;
        let mut seen_dot = false;
        while let Some(ch) = self.peek() {
            if ch.is_ascii_digit() {
                self.pos += 1;
            } else if ch == '.' && !seen_dot {
                seen_dot = true;
                self.pos += 1;
            } else {
                break;
            }
        }
        // 科学计数法：仅当 e/E 后面确实跟着（带符号的）数字时才消费，否则回退。
        if matches!(self.peek(), Some('e') | Some('E')) {
            let save = self.pos;
            self.pos += 1;
            if matches!(self.peek(), Some('+') | Some('-')) {
                self.pos += 1;
            }
            let exponent_start = self.pos;
            while let Some(ch) = self.peek() {
                if ch.is_ascii_digit() {
                    self.pos += 1;
                } else {
                    break;
                }
            }
            if self.pos == exponent_start {
                self.pos = save;
            }
        }
        let literal: String = self.chars[start..self.pos].iter().collect();
        match literal.parse::<f64>() {
            Ok(value) if value.is_finite() => Ok(value),
            _ => Err(CalcError::InvalidNumber(literal)),
        }
    }
}

fn argument_count(name: &str, expected: &'static str, count: usize) -> Result<(), CalcError> {
    if count == expected_count(expected) {
        Ok(())
    } else {
        Err(CalcError::WrongArgumentCount {
            name: name.to_string(),
            expected,
            actual: count,
        })
    }
}

/// `expected` 只由本模块内部传入的固定字符串决定。
fn expected_count(expected: &'static str) -> usize {
    match expected {
        "1" => 1,
        "2" => 2,
        _ => usize::MAX,
    }
}

fn apply_function(name: &str, args: &[f64]) -> Result<f64, CalcError> {
    let unary = |expected: &'static str| argument_count(name, expected, args.len());
    match name {
        "sqrt" => {
            unary("1")?;
            let x = args[0];
            if x < 0.0 {
                return Err(CalcError::MathDomain { function: "sqrt".into() });
            }
            Ok(x.sqrt())
        }
        "cbrt" => {
            unary("1")?;
            Ok(args[0].cbrt())
        }
        "abs" => {
            unary("1")?;
            Ok(args[0].abs())
        }
        "sin" => {
            unary("1")?;
            Ok(args[0].sin())
        }
        "cos" => {
            unary("1")?;
            Ok(args[0].cos())
        }
        "tan" => {
            unary("1")?;
            Ok(args[0].tan())
        }
        "asin" => {
            unary("1")?;
            let x = args[0];
            if !(-1.0..=1.0).contains(&x) {
                return Err(CalcError::MathDomain { function: "asin".into() });
            }
            Ok(x.asin())
        }
        "acos" => {
            unary("1")?;
            let x = args[0];
            if !(-1.0..=1.0).contains(&x) {
                return Err(CalcError::MathDomain { function: "acos".into() });
            }
            Ok(x.acos())
        }
        "atan" => {
            unary("1")?;
            Ok(args[0].atan())
        }
        "sinh" => {
            unary("1")?;
            Ok(args[0].sinh())
        }
        "cosh" => {
            unary("1")?;
            Ok(args[0].cosh())
        }
        "tanh" => {
            unary("1")?;
            Ok(args[0].tanh())
        }
        "exp" => {
            unary("1")?;
            Ok(args[0].exp())
        }
        "ln" => {
            unary("1")?;
            let x = args[0];
            if x <= 0.0 {
                return Err(CalcError::MathDomain { function: "ln".into() });
            }
            Ok(x.ln())
        }
        "log" => {
            if args.len() == 2 {
                let (x, base) = (args[0], args[1]);
                if x <= 0.0 || base <= 0.0 || base == 1.0 {
                    return Err(CalcError::MathDomain { function: "log".into() });
                }
                return Ok(x.log(base));
            }
            if args.len() != 1 {
                return Err(CalcError::WrongArgumentCount {
                    name: "log".to_string(),
                    expected: "1 or 2",
                    actual: args.len(),
                });
            }
            let x = args[0];
            if x <= 0.0 {
                return Err(CalcError::MathDomain { function: "log".into() });
            }
            Ok(x.log10())
        }
        "log10" | "log2" => {
            unary("1")?;
            let x = args[0];
            if x <= 0.0 {
                return Err(CalcError::MathDomain { function: name.to_string() });
            }
            Ok(if name == "log2" { x.log2() } else { x.log10() })
        }
        "floor" => {
            unary("1")?;
            Ok(args[0].floor())
        }
        "ceil" => {
            unary("1")?;
            Ok(args[0].ceil())
        }
        "round" => {
            unary("1")?;
            Ok(args[0].round())
        }
        "trunc" => {
            unary("1")?;
            Ok(args[0].trunc())
        }
        "min" => {
            unary("2")?;
            Ok(args[0].min(args[1]))
        }
        "max" => {
            unary("2")?;
            Ok(args[0].max(args[1]))
        }
        "pow" => {
            unary("2")?;
            Ok(args[0].powf(args[1]))
        }
        _ => Err(CalcError::UnknownFunction(name.to_string())),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 浮点近似断言的小辅助（避免额外引入 dev-dependency）。
    fn assert_close(actual: f64, expected: f64) {
        assert!(
            (actual - expected).abs() <= 1e-9 * expected.abs().max(1.0),
            "expected {expected}, got {actual}"
        );
    }

    fn eval(expression: &str) -> f64 {
        evaluate(expression).unwrap_or_else(|error| panic!("{expression}: {error}"))
    }

    #[test]
    fn basic_arithmetic_and_precedence() {
        assert_eq!(eval("1+2"), 3.0);
        assert_eq!(eval("2+3*4"), 14.0);
        assert_eq!(eval("(2+3)*4"), 20.0);
        assert_eq!(eval("10-3-2"), 5.0);
        assert_eq!(eval("20/4/2"), 2.5);
        assert_eq!(eval("7%4"), 3.0);
        assert_eq!(eval("2+7%4*3"), 11.0);
        assert_eq!(eval("10.5%3"), 1.5);
        assert_eq!(eval(" 1 + 2 \t * 3 "), 7.0);
    }

    #[test]
    fn unary_and_power_semantics() {
        assert_eq!(eval("-5"), -5.0);
        assert_eq!(eval("--5"), 5.0);
        assert_eq!(eval("+5"), 5.0);
        assert_eq!(eval("2*-3"), -6.0);
        assert_eq!(eval("-2^2"), -4.0);
        assert_eq!(eval("(-2)^2"), 4.0);
        assert_eq!(eval("2^3^2"), 512.0);
        assert_eq!(eval("2^-2"), 0.25);
        assert_eq!(eval("4^0.5"), 2.0);
        assert_eq!(eval("2^3*2"), 16.0);
    }

    #[test]
    fn constants_and_functions() {
        assert_close(eval("pi"), std::f64::consts::PI);
        assert_close(eval("e"), std::f64::consts::E);
        assert_close(eval("tau"), std::f64::consts::TAU);
        assert_close(eval("2*pi"), std::f64::consts::TAU);
        assert_close(eval("PI"), std::f64::consts::PI);
        assert_eq!(eval("sqrt(9)"), 3.0);
        assert_eq!(eval("SQRT(16)"), 4.0);
        assert_eq!(eval("cbrt(27)"), 3.0);
        assert_eq!(eval("abs(-4)"), 4.0);
        assert_close(eval("sin(0)"), 0.0);
        assert_close(eval("cos(0)"), 1.0);
        assert_close(eval("tan(0)"), 0.0);
        assert_close(eval("asin(1)"), std::f64::consts::FRAC_PI_2);
        assert_close(eval("acos(1)"), 0.0);
        assert_close(eval("atan(1)"), std::f64::consts::FRAC_PI_4);
        assert_close(eval("sinh(0)"), 0.0);
        assert_close(eval("cosh(0)"), 1.0);
        assert_close(eval("tanh(0)"), 0.0);
        assert_close(eval("exp(0)"), 1.0);
        assert_close(eval("ln(e)"), 1.0);
        assert_close(eval("log(1000)"), 3.0);
        assert_close(eval("log(8, 2)"), 3.0);
        assert_close(eval("log10(100)"), 2.0);
        assert_close(eval("log2(8)"), 3.0);
        assert_eq!(eval("floor(2.9)"), 2.0);
        assert_eq!(eval("ceil(2.1)"), 3.0);
        assert_eq!(eval("round(2.5)"), 3.0);
        assert_eq!(eval("trunc(-2.9)"), -2.0);
        assert_eq!(eval("min(3, 1+1)"), 2.0);
        assert_eq!(eval("max(3, 1+1)"), 3.0);
        assert_eq!(eval("pow(2, 10)"), 1024.0);
        assert_eq!(eval("sqrt(abs(-9)) + min(1, 2)"), 4.0);
    }

    #[test]
    fn scientific_notation_and_unicode_input() {
        assert_eq!(eval("1e3"), 1000.0);
        assert_eq!(eval("1E-3"), 0.001);
        assert_eq!(eval("2.5e2"), 250.0);
        assert_eq!(eval(".5 + .5"), 1.0);
        assert_eq!(eval("5."), 5.0);
        assert_eq!(eval("2×3"), 6.0);
        assert_eq!(eval("6÷2"), 3.0);
        assert_eq!(eval("3−1"), 2.0);
        assert_close(eval("π*2"), std::f64::consts::TAU);
        assert_eq!(eval("１＋２×３"), 7.0);
        assert_eq!(eval("（１＋２）＊４"), 12.0);
    }

    #[test]
    fn division_and_modulo_by_zero() {
        assert_eq!(evaluate("1/0"), Err(CalcError::DivisionByZero));
        assert_eq!(evaluate("1/(2-2)"), Err(CalcError::DivisionByZero));
        assert_eq!(evaluate("1/(-0)"), Err(CalcError::DivisionByZero));
        assert_eq!(evaluate("5%0"), Err(CalcError::ModuloByZero));
        assert_eq!(evaluate("5%(3-3)"), Err(CalcError::ModuloByZero));
    }

    #[test]
    fn domain_errors_are_reported_not_nan() {
        assert_eq!(
            evaluate("sqrt(-1)"),
            Err(CalcError::MathDomain { function: "sqrt".into() })
        );
        assert_eq!(
            evaluate("ln(0)"),
            Err(CalcError::MathDomain { function: "ln".into() })
        );
        assert_eq!(
            evaluate("log(-1)"),
            Err(CalcError::MathDomain { function: "log".into() })
        );
        assert_eq!(
            evaluate("log(8, 1)"),
            Err(CalcError::MathDomain { function: "log".into() })
        );
        assert_eq!(
            evaluate("log2(0)"),
            Err(CalcError::MathDomain { function: "log2".into() })
        );
        assert_eq!(
            evaluate("asin(2)"),
            Err(CalcError::MathDomain { function: "asin".into() })
        );
        assert_eq!(
            evaluate("acos(-2)"),
            Err(CalcError::MathDomain { function: "acos".into() })
        );
    }

    #[test]
    fn syntax_errors_are_clear() {
        assert_eq!(evaluate(""), Err(CalcError::EmptyExpression));
        assert_eq!(evaluate("   \t "), Err(CalcError::EmptyExpression));
        assert_eq!(evaluate("1+"), Err(CalcError::IncompleteExpression));
        assert_eq!(evaluate("-"), Err(CalcError::IncompleteExpression));
        assert_eq!(evaluate("(1+2"), Err(CalcError::MissingClosingParen));
        assert_eq!(evaluate("sqrt(4"), Err(CalcError::MissingClosingParen));
        assert_eq!(evaluate("min(1, 2"), Err(CalcError::MissingClosingParen));
        assert_eq!(
            evaluate("foo(1)"),
            Err(CalcError::UnknownFunction("foo".into()))
        );
        assert_eq!(
            evaluate("2*foo"),
            Err(CalcError::UnknownIdentifier("foo".into()))
        );
        assert_eq!(
            evaluate("sqrt(1, 2)"),
            Err(CalcError::WrongArgumentCount {
                name: "sqrt".into(),
                expected: "1",
                actual: 2,
            })
        );
        assert_eq!(
            evaluate("min(1)"),
            Err(CalcError::WrongArgumentCount {
                name: "min".into(),
                expected: "2",
                actual: 1,
            })
        );
        assert_eq!(
            evaluate("log()"),
            Err(CalcError::WrongArgumentCount {
                name: "log".into(),
                expected: "1 or 2",
                actual: 0,
            })
        );
        assert_eq!(
            evaluate("log(1, 2, 3)"),
            Err(CalcError::WrongArgumentCount {
                name: "log".into(),
                expected: "1 or 2",
                actual: 3,
            })
        );
        assert_eq!(evaluate("()"), Err(CalcError::UnexpectedToken(")".into())));
        assert_eq!(evaluate("1+*2"), Err(CalcError::UnexpectedCharacter('*')));
        assert_eq!(evaluate("@"), Err(CalcError::UnexpectedCharacter('@')));
        assert_eq!(
            evaluate("1 2"),
            Err(CalcError::UnexpectedToken("2".into()))
        );
        assert_eq!(
            evaluate("1+2)"),
            Err(CalcError::UnexpectedToken(")".into()))
        );
        assert_eq!(
            evaluate("2pi"),
            Err(CalcError::UnexpectedToken("pi".into()))
        );
        assert_eq!(
            evaluate("min(1 2)"),
            Err(CalcError::UnexpectedToken("2)".into()))
        );
        assert_eq!(
            evaluate("1e999"),
            Err(CalcError::InvalidNumber("1e999".into()))
        );
        assert_eq!(evaluate("."), Err(CalcError::InvalidNumber(".".into())));
        assert_eq!(
            evaluate("1.2.3"),
            Err(CalcError::UnexpectedToken(".3".into()))
        );
    }

    #[test]
    fn non_finite_results_are_errors() {
        assert_eq!(evaluate("0^-1"), Err(CalcError::NonFiniteResult));
        assert_eq!(evaluate("1e308*10"), Err(CalcError::NonFiniteResult));
        assert_eq!(evaluate("exp(1000)"), Err(CalcError::NonFiniteResult));
        assert_eq!(evaluate("(-8)^(1/3)"), Err(CalcError::NonFiniteResult));
    }

    #[test]
    fn deep_nesting_and_long_inputs_do_not_panic() {
        let deep = format!("{}1{}", "(".repeat(500), ")".repeat(500));
        assert_eq!(evaluate(&deep), Err(CalcError::ExpressionTooDeep));

        let unary_chain = format!("{}1", "-".repeat(500));
        assert_eq!(evaluate(&unary_chain), Err(CalcError::ExpressionTooDeep));

        let power_chain = (0..300).map(|_| "2").collect::<Vec<_>>().join("^");
        assert_eq!(evaluate(&power_chain), Err(CalcError::ExpressionTooDeep));

        // 合理的嵌套深度仍然可用。
        let ok_depth = format!("{}1{}", "(".repeat(64), ")".repeat(64));
        assert_eq!(evaluate(&ok_depth), Ok(1.0));

        // 大量无效输入只返回错误。
        for input in [
            "(((", ")))", "1//2", "///", "1+*", "*1", "1..2", "pi(", "sin", "sin()",
            "log(1,2,3)", "1e", "1e+", "--", "2^^3", "1,2", "sqrt()", "0x10", "1_000",
        ] {
            assert!(evaluate(input).is_err(), "{input:?} should be rejected");
        }
    }

    #[test]
    fn error_messages_are_localized() {
        let error = CalcError::DivisionByZero;
        assert_eq!(error.to_string(), "不能除以零");
        assert_eq!(error.message(Language::En), "Cannot divide by zero");
        assert_eq!(
            CalcError::UnexpectedToken("x".into()).message(Language::Zh),
            "无法解析：x"
        );
        assert_eq!(
            CalcError::UnexpectedToken("x".into()).message(Language::En),
            "Cannot parse: x"
        );
    }

    #[test]
    fn format_number_matches_display_expectations() {
        assert_eq!(format_number(42.0), "42");
        assert_eq!(format_number(-42.0), "-42");
        assert_eq!(format_number(0.0), "0");
        assert_eq!(format_number(-0.0), "0");
        assert_eq!(format_number(2.5), "2.5");
        assert_eq!(format_number(-2.5), "-2.5");
        assert_eq!(format_number(0.1 + 0.2), "0.3");
        assert_eq!(format_number(1.0 / 3.0), "0.3333333333");
        assert_eq!(format_number(2.0 / 3.0), "0.6666666667");
        assert_eq!(format_number(1.2345678901234), "1.23456789");
        assert_eq!(format_number(123.45), "123.45");
        assert_eq!(format_number(100.5), "100.5");
        assert_eq!(format_number(0.0001), "0.0001");
        assert_eq!(format_number(0.000123), "0.000123");
        assert_eq!(format_number(0.00001), "1e-05");
        assert_eq!(format_number(1e20), "1e+20");
        assert_eq!(format_number(-1.5e-7), "-1.5e-07");
        assert_eq!(format_number(1e100), "1e+100");
        assert_eq!(format_number(9_999_999_999.5), "1e+10");
        assert_eq!(format_number((i64::MAX as f64) as f64), "9.223372037e+18");
        assert_eq!(format_number(f64::NAN), "NaN");
        assert_eq!(format_number(f64::INFINITY), "inf");
        assert_eq!(format_number(f64::NEG_INFINITY), "-inf");
    }

    #[test]
    fn formatted_results_round_trip_through_display() {
        for expression in ["1+2", "0.1+0.2", "1/3", "sqrt(2)", "2^0.5", "pi*100", "1e-7"] {
            let value = eval(expression);
            let text = format_number(value);
            let parsed: f64 = text.parse().unwrap_or_else(|_| panic!("cannot parse {text}"));
            assert!(
                (parsed - value).abs() <= 1e-9 * value.abs().max(1.0),
                "{expression}: {value} formatted as {text}"
            );
        }
    }
}
