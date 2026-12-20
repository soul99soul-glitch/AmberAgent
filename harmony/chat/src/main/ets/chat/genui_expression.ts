// Only the wire boundary accepts shorthand. Persisted v2 string constants stay literal.
import type { JsonValue, JsonObject } from './json.ts';
import { GENUI_ALLOWED_FORMULA_FUNCTIONS, GENUI_MAX_FORMULA_OPS, isValidGenUiIdentifier,
  validateGenUiFormula } from './genui_contract.ts';

const OPERATORS: string[][] = [['||'], ['&&'], ['==', '!='], ['>=', '<=', '>', '<'], ['+', '-'], ['*', '/']];
const NAMES: Record<string, string> = {
  '||': 'or', '&&': 'and', '==': 'eq', '!=': 'neq', '>=': 'gte', '<=': 'lte', '>': 'gt', '<': 'lt',
  '+': 'add', '-': 'sub', '*': 'mul', '/': 'div',
};

class Expression {
  private pos: number = 0;
  private remaining: number = GENUI_MAX_FORMULA_OPS;

  constructor(private source: string, private data: JsonObject, private computed: JsonObject) {}

  private space(): void {
    while (this.pos < this.source.length && /\s/.test(this.source[this.pos])) this.pos++;
  }

  private take(token: string): boolean {
    this.space();
    if (!this.source.startsWith(token, this.pos)) return false;
    this.pos += token.length;
    return true;
  }

  private primary(): JsonValue {
    if (--this.remaining < 0) throw new Error('expression budget');
    if (this.take('!')) return { fn: 'not', args: [this.primary()] };
    if (this.take('-')) return { fn: 'sub', args: [0, this.primary()] };
    if (this.take('(')) {
      const inner = this.binary(0);
      if (!this.take(')')) throw new Error('missing )');
      return inner;
    }
    const tail = this.source.slice(this.pos);
    const quote = tail[0];
    if (quote === '"' || quote === "'") {
      this.pos++;
      let literal = '';
      while (this.pos < this.source.length) {
        let ch = this.source[this.pos++];
        if (ch === quote) return literal;
        if (ch === '\\') {
          ch = this.source[this.pos++];
          if (ch !== quote && ch !== '\\') throw new Error('invalid escape');
        }
        literal += ch;
      }
      throw new Error('unclosed literal');
    }
    const token = /^(?:\/(?:data|computed)\/[A-Za-z][\w-]{0,47}|[A-Za-z]\w*|(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)/.exec(tail)?.[0];
    if (!token) throw new Error('expected operand');
    this.pos += token.length;
    if (token[0] === '/') {
      // A hyphen inside an existing key wins, otherwise it starts subtraction.
      const scope = token.startsWith('/data/') ? this.data : this.computed;
      const offset = token.lastIndexOf('/') + 1;
      let key = token.slice(offset);
      while (key.includes('-') && !Object.prototype.hasOwnProperty.call(scope, key)) {
        key = key.slice(0, key.lastIndexOf('-'));
      }
      this.pos -= token.length - offset - key.length;
      return { ref: token.slice(0, offset) + key };
    }
    if (token === 'true' || token === 'false') return token === 'true';
    if (/^[.0-9]/.test(token)) return Number(token);
    if (this.take('(')) {
      if (!GENUI_ALLOWED_FORMULA_FUNCTIONS.has(token)) throw new Error('unknown function');
      const args: JsonValue[] = [];
      do { args.push(this.binary(0)); } while (this.take(','));
      if (!this.take(')')) throw new Error('missing )');
      return { fn: token, args };
    }
    const inData = Object.prototype.hasOwnProperty.call(this.data, token);
    if (!isValidGenUiIdentifier(token) || inData === Object.prototype.hasOwnProperty.call(this.computed, token)) {
      throw new Error('unresolved name');
    }
    return { ref: (inData ? '/data/' : '/computed/') + token };
  }

  private binary(level: number): JsonValue {
    if (level === OPERATORS.length) return this.primary();
    let left = this.binary(level + 1);
    while (true) {
      const op = OPERATORS[level].find((candidate: string): boolean => this.take(candidate));
      if (!op) return left;
      left = { fn: NAMES[op], args: [left, this.binary(level + 1)] };
    }
  }

  parse(): JsonValue {
    const result = this.binary(0);
    this.space();
    if (this.pos !== this.source.length) throw new Error('unexpected suffix');
    return result;
  }
}

export const compileGenUiExpression = (source: string, data: JsonObject, computed: JsonObject): JsonValue => {
  try {
    const tree = new Expression(source, data, computed).parse();
    return validateGenUiFormula(tree) === null ? tree : null;
  } catch {
    return null;
  }
};
