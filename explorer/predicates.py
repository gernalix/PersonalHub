"""Small boolean grammar for row-level search. No SQL or Python evaluation."""
import re
from .search_index import normalize, term_query

TOKEN = re.compile(r'\s*(?:"((?:[^"\\]|\\.)*)"|([()])|([^\s()"]+))')


def parse(text):
    if len(text)>2000:
        raise ValueError("Espressione troppo lunga")
    tokens = []
    pos = 0
    text = text.strip()
    while pos<len(text):
        m = TOKEN.match(text,pos)
        if not m:
            raise ValueError("Virgolette incomplete")
        phrase,paren,word = m.groups()
        if phrase is not None:
            tokens.append(("term",normalize(re.sub(r"\\(.)",r"\1",phrase))))
        elif paren or word.upper() in ("AND","OR","NOT"):
            tokens.append((paren or word.upper(),""))
        else:
            tokens.append(("term",normalize(word)))
        pos = m.end()
    if not tokens or len(tokens)>80:
        raise ValueError("Numero di termini non valido")
    pos = 0
    def consume(kind):
        nonlocal pos
        if pos<len(tokens) and tokens[pos][0]==kind:
            pos+=1
            return True
        return False
    def atom():
        if consume("NOT"):
            return ("NOT",atom())
        if consume("("):
            inner = disjunction()
            if not consume(")"):
                raise ValueError("Parentesi incompleta")
            return inner
        if consume("term") and tokens[pos-1][1]:
            return tokens[pos-1]
        raise ValueError("Termine atteso")
    def conjunction():
        node = atom()
        while consume("AND"):
            node = ("AND",node,atom())
        return node
    def disjunction():
        node = conjunction()
        while consume("OR"):
            node = ("OR",node,conjunction())
        return node
    result = disjunction()
    if pos!=len(tokens):
        raise ValueError("Operatore atteso")
    return result


def terms(node):
    if node[0]=="term":
        return {node[1]}
    return set().union(*(terms(child) for child in node[1:]))


def evaluate(node,hits):
    op = node[0]
    if op=="term":
        return bool(hits[node[1]]),hits[node[1]]
    valid,left = evaluate(node[1],hits)
    if op=="NOT":
        return not valid,[]
    right_ok,right = evaluate(node[2],hits)
    if op=="AND":
        return valid and right_ok,left+right if valid and right_ok else []
    return valid or right_ok,(left if valid else [])+(right if right_ok else [])


def candidate_query(node):
    op = node[0]
    if op=="term":
        return term_query(node[1])
    if op=="NOT":
        return None
    a,b = (candidate_query(child) for child in node[1:])
    if a and b:
        return f"({a} {op} {b})"
    return (a or b) if op=="AND" else None
