import {t} from './i18n/index.js';
// The API treats category and suburb as free text; the product offers fixed lists so that
// filters always match what sellers chose. Keys are the stored values.
export const CATEGORIES = [
  {key: 'furniture'},
  {key: 'electronics'},
  {key: 'clothing'},
  {key: 'books'},
  {key: 'sports'},
  {key: 'home'},
  {key: 'kids'},
  {key: 'other'}
];

export const categoryOf = key => CATEGORIES.find(c => c.key === key) || CATEGORIES[CATEGORIES.length - 1];
export const categoryLabel = key => t(`cat.${categoryOf(key).key}`);

export const SUBURBS = [
  'Abbotsford', 'Albert Park', 'Armadale', 'Brunswick', 'Brunswick East', 'Burwood', 'Camberwell', 'Carlton',
  'Carlton North', 'Caulfield', 'Clifton Hill', 'Collingwood', 'Coburg', 'Docklands', 'Elwood', 'Fitzroy',
  'Fitzroy North', 'Footscray', 'Glen Waverley', 'Hawthorn', 'Kensington', 'Malvern', 'Melbourne CBD', 'Northcote',
  'Prahran', 'Richmond', 'South Yarra', 'Southbank', 'St Kilda', 'Thornbury', 'Williamstown', 'Yarraville'
];
