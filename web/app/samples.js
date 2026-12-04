// Sample listings are real listings created by scripts/seed-samples.py. They carry a fixed prefix in the
// description so every client can label them; the prefix is stripped before the text is shown.
export const SAMPLE_MARK = '[Sample] ';
export const isSample = item => (item.description || '').startsWith(SAMPLE_MARK);
export const cleanDescription = item => isSample(item) ? item.description.slice(SAMPLE_MARK.length) : item.description;
